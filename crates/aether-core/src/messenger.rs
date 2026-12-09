//! End-to-End Encrypted Off-Grid Messaging Session Layer (AETHER v0.4.0).
//!
//! Binds RFC-0001 primitives into a complete, ready-to-chat API:
//! - Instant offline pairing via shared secret passphrase or X25519/PQXDH root key
//! - Directional key separation (Alice->Bob vs Bob->Alice) to prevent reflection
//! - ChaCha20-Poly1305 AEAD over 190-byte padded InnerPlaintext
//! - Rotating 8-byte GNSS oblivious tags with O(1) lookup across a 73-hour DTN window
//! - Elligator-2 (+2 MSB) ephemeral key obfuscation & asymmetric BLAKE3-PoW (D=18)

use std::collections::{HashMap, HashSet};
use blake3::Hasher;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Key, Nonce};
use rand_core::{CryptoRngCore, RngCore};
use thiserror::Error;
use zeroize::{Zeroize, ZeroizeOnDrop};

use crate::decay::{resolve_gnss_epoch, MAX_DTN_AGE_HOURS, MAX_FUTURE_DRIFT_HOURS};
use crate::dtn::{DtnNode, IngestDecision};
use crate::elligator::generate_elligator2_ephemeral;
use crate::pow::{seal_packet_with_pow, verify_packet_pow, POW_DIFFICULTY_MIN};
use crate::tag::{derive_session_tag, ObliviousTagIndex, TagChainState};
use crate::wire::{
    CtrlByte, InnerPlaintext, OuterPacket, PacketClass, INNER_PLAINTEXT_SIZE, MAX_INNER_PAYLOAD,
    PACKET_SIZE,
};

/// Nagłówek pliku stanu (`export_state`), wersja 1.
const STATE_MAGIC: &[u8] = b"AETHST01";

/// Okno przesuwne tagów odbiorczych: ile numerów `seq` wstecz od najwyższego odebranego
/// (tolerancja zmiany kolejności przez DTN) i ile do przodu (wiadomości jeszcze w drodze).
pub const RX_WINDOW_BACK: u32 = 32;
pub const RX_WINDOW_AHEAD: u32 = 64;

#[derive(Debug, Error)]
pub enum MessengerError {
    #[error("Unknown contact ID")]
    UnknownContact,
    #[error("Message too long for atomic 254 B frame (> 182 UTF-8 bytes)")]
    MessageTooLong,
    #[error("AEAD encryption/decryption failed")]
    CryptoFailure,
    #[error("Wire encoding error")]
    WireFailure,
    #[error("Corrupted or foreign engine state file")]
    CorruptedState,
}

#[derive(Clone, Zeroize, ZeroizeOnDrop)]
pub struct PeerSession {
    pub contact_id: u32,
    pub display_name: String,
    pub tx_enc_key: [u8; 32],
    pub rx_enc_key: [u8; 32],
    pub tx_tag_chain: TagChainState,
    /// Stan łańcucha tagów odbiorczych na początku okna przesuwnego.
    pub rx_tag_chain: TagChainState,
    /// Najwyższy odebrany `seq` + 1 (0 = nic jeszcze nie odebrano).
    pub rx_next_seq: u32,
}

/// Derives directional TX/RX encryption and oblivious tag keys from a shared secret
/// (either a PQXDH `SK_root` or an offline pairing code).
/// `is_initiator = true` on Phone A and `false` on Phone B prevents key/nonce reuse.
pub fn derive_paired_session(
    contact_id: u32,
    display_name: &str,
    shared_secret_passphrase: &str,
    is_initiator: bool,
) -> PeerSession {
    // Stretch passphrase deterministically with BLAKE3 KDF domain separation
    let mut master_h = Hasher::new();
    master_h.update(b"AETHER_PAIRING_MASTER_v04");
    master_h.update(shared_secret_passphrase.trim().as_bytes());
    let master = *master_h.finalize().as_bytes();

    let key_a_to_b = *blake3::keyed_hash(&master, b"AETHER_ENC_A2B_v1").as_bytes();
    let key_b_to_a = *blake3::keyed_hash(&master, b"AETHER_ENC_B2A_v1").as_bytes();
    let tag_a_to_b = *blake3::keyed_hash(&master, b"AETHER_TAG_A2B_v1").as_bytes();
    let tag_b_to_a = *blake3::keyed_hash(&master, b"AETHER_TAG_B2A_v1").as_bytes();

    let (tx_enc_key, rx_enc_key, tx_tag_key, rx_tag_key) = if is_initiator {
        (key_a_to_b, key_b_to_a, tag_a_to_b, tag_b_to_a)
    } else {
        (key_b_to_a, key_a_to_b, tag_b_to_a, tag_a_to_b)
    };

    PeerSession {
        contact_id,
        display_name: display_name.to_string(),
        tx_enc_key,
        rx_enc_key,
        tx_tag_chain: TagChainState {
            contact_id,
            chain_tag_key: tx_tag_key,
            next_seq: 0,
        },
        rx_tag_chain: TagChainState {
            contact_id,
            chain_tag_key: rx_tag_key,
            next_seq: 0,
        },
        rx_next_seq: 0,
    }
}

fn derive_aead_key_nonce(base_key: &[u8; 32], ephemeral_rep: &[u8; 32], epoch_hour: u64) -> ([u8; 32], [u8; 12]) {
    let mut hk = Hasher::new_keyed(base_key);
    hk.update(b"AETHER_MSG_KEY_v1");
    hk.update(ephemeral_rep);
    hk.update(&epoch_hour.to_be_bytes());
    let k = *hk.finalize().as_bytes();

    let mut hn = Hasher::new_keyed(base_key);
    hn.update(b"AETHER_MSG_NONCE_v1");
    hn.update(ephemeral_rep);
    hn.update(&epoch_hour.to_be_bytes());
    let n_full = hn.finalize();
    let mut nonce = [0u8; 12];
    nonce.copy_from_slice(&n_full.as_bytes()[0..12]);
    (k, nonce)
}

#[derive(Debug, PartialEq, Eq)]
pub enum ReceivedEvent {
    DecryptedMessage {
        contact_id: u32,
        sender_name: String,
        seq: u32,
        text: String,
        epoch_hour: u64,
    },
    BufferedForRelay {
        sid: u64,
        pow_bits: u8,
    },
    DuplicateIgnored,
    DroppedGeometricDecay,
    Rejected {
        reason: &'static str,
    },
}

/// Complete high-level off-grid messenger engine combining E2E chat + DTN courier relay.
pub struct AetherMessenger {
    pub dtn: DtnNode,
    pub sessions: HashMap<u32, PeerSession>,
    /// Własne ramki (SID -> ramka, epoka) oferowane przy każdym spotkaniu aż do wygaśnięcia (72 h).
    pub outbox: HashMap<u64, (OuterPacket, u64)>,
    relay_cursor: usize,
    /// Epoka, dla której zbudowano indeks tagów (`None` = indeks do przebudowy).
    indexed_epoch: Option<u64>,
}

impl AetherMessenger {
    pub fn new(max_buffer_packets: usize) -> Self {
        Self {
            dtn: DtnNode::new(max_buffer_packets),
            sessions: HashMap::new(),
            outbox: HashMap::new(),
            relay_cursor: 0,
            indexed_epoch: None,
        }
    }

    /// Pairs a contact using a shared passphrase (e.g. spoken in person or scanned via QR).
    pub fn pair_contact(
        &mut self,
        contact_id: u32,
        display_name: &str,
        passphrase: &str,
        is_initiator: bool,
        current_epoch_hour: u64,
    ) {
        let session = derive_paired_session(contact_id, display_name, passphrase, is_initiator);
        self.sessions.insert(contact_id, session);
        self.rebuild_tag_index(current_epoch_hour);
    }

    /// Liczniki sesji do trwałego zapisu: (następny `seq` nadawczy, najwyższy odebrany `seq` + 1).
    pub fn session_counters(&self, contact_id: u32) -> Option<(u32, u32)> {
        self.sessions
            .get(&contact_id)
            .map(|s| (s.tx_tag_chain.next_seq, s.rx_next_seq))
    }

    /// Odtwarza liczniki po restarcie aplikacji. Tylko do przodu: łańcucha haszy nie da się cofnąć,
    /// a ponowne użycie `seq` nadawczego powtórzyłoby tagi.
    pub fn restore_session_counters(
        &mut self,
        contact_id: u32,
        tx_next_seq: u32,
        rx_next_seq: u32,
        current_epoch_hour: u64,
    ) {
        let Some(s) = self.sessions.get_mut(&contact_id) else {
            return;
        };
        while s.tx_tag_chain.next_seq < tx_next_seq {
            s.tx_tag_chain.advance();
        }
        s.rx_next_seq = s.rx_next_seq.max(rx_next_seq);
        self.rebuild_tag_index(current_epoch_hour);
    }

    /// Przebudowuje indeks O(1) tagów wszystkich kontaktów: okno `seq` wokół najwyższego
    /// odebranego numeru × wszystkie epoki akceptowane przez DTN ([-72 h, +1 h]).
    fn rebuild_tag_index(&mut self, current_epoch_hour: u64) {
        let mut index = ObliviousTagIndex::new();
        let first_ep = current_epoch_hour.saturating_sub(MAX_DTN_AGE_HOURS);
        let last_ep = current_epoch_hour.saturating_add(MAX_FUTURE_DRIFT_HOURS);
        for session in self.sessions.values_mut() {
            let window_start = session.rx_next_seq.saturating_sub(RX_WINDOW_BACK);
            while session.rx_tag_chain.next_seq < window_start {
                session.rx_tag_chain.advance();
            }
            let window_end = session.rx_next_seq.saturating_add(RX_WINDOW_AHEAD);
            let mut chain = session.rx_tag_chain.clone();
            while chain.next_seq < window_end {
                let (msg_tag_key, seq) = chain.advance();
                for ep in first_ep..=last_ep {
                    index.insert(derive_session_tag(&msg_tag_key, ep), session.contact_id, seq);
                }
            }
        }
        self.dtn.tag_index = index;
        self.indexed_epoch = Some(current_epoch_hour);
    }

    /// Przesuwa okno odbiorcze za najwyższy odebrany `seq` danego kontaktu.
    fn advance_rx_window(&mut self, contact_id: u32, seq: u32, current_epoch_hour: u64) {
        let Some(s) = self.sessions.get_mut(&contact_id) else {
            return;
        };
        if seq >= s.rx_next_seq {
            s.rx_next_seq = seq.saturating_add(1);
            self.rebuild_tag_index(current_epoch_hour);
        }
    }

    /// Encrypts a UTF-8 text message into a valid 254-byte white-noise RFC-0001 packet
    /// (Elligator-2 + ChaCha20-Poly1305 + GNSS Oblivious Tag + BLAKE3-PoW D=18).
    pub fn compose_message_packet(
        &mut self,
        contact_id: u32,
        text: &str,
        decay_class: u8,
        current_epoch_hour: u64,
        rng: &mut impl CryptoRngCore,
    ) -> Result<[u8; PACKET_SIZE], MessengerError> {
        let payload_bytes = text.as_bytes();
        if payload_bytes.len() > MAX_INNER_PAYLOAD {
            return Err(MessengerError::MessageTooLong);
        }

        let session = self
            .sessions
            .get_mut(&contact_id)
            .ok_or(MessengerError::UnknownContact)?;

        let (msg_tag_key, seq) = session.tx_tag_chain.advance();
        let oblivious_tag = derive_session_tag(&msg_tag_key, current_epoch_hour);
        let (_, _, ephemeral_rep) = generate_elligator2_ephemeral(rng);

        let inner = InnerPlaintext {
            codec_id: 0b00, // UTF-8 atomic (upgrades seamlessly to 0b10 when SLM weights attached)
            frag_mode: 0b00,
            has_htlc: false,
            priority: decay_class >= 0x0C,
            seq_or_obj_id: seq,
            pn_or_esi: 0,
            payload: payload_bytes.to_vec(),
        };
        let mut inner_buf = inner.encode(rng).map_err(|_| MessengerError::WireFailure)?;

        let ctrl = CtrlByte {
            proto_ver: 0,
            packet_class: PacketClass::DataRatchet,
            decay_class: decay_class & 0x0F,
        };
        let ctrl_plain = ctrl.to_u8();
        let epoch_lsb_plain = (current_epoch_hour & 0xFF) as u8;

        let mut raw = [0u8; PACKET_SIZE];
        raw[0..8].copy_from_slice(&oblivious_tag);
        raw[8..40].copy_from_slice(&ephemeral_rep);

        // Build 42-byte AAD_core = tag[0..8] || rep[8..40] || ctrl_plain || epoch_lsb_plain
        let mut aad = [0u8; 42];
        aad[0..40].copy_from_slice(&raw[0..40]);
        aad[40] = ctrl_plain;
        aad[41] = epoch_lsb_plain;

        let (mut aead_k, aead_n) = derive_aead_key_nonce(&session.tx_enc_key, &ephemeral_rep, current_epoch_hour);
        let cipher = ChaCha20Poly1305::new(Key::from_slice(&aead_k));
        let ct_and_tag = cipher
            .encrypt(
                Nonce::from_slice(&aead_n),
                Payload {
                    msg: &inner_buf,
                    aad: &aad,
                },
            )
            .map_err(|_| MessengerError::CryptoFailure)?;
        aead_k.zeroize();
        inner_buf.zeroize();

        // 190 B ciphertext + 16 B Poly1305 tag = 206 B
        raw[48..254].copy_from_slice(&ct_and_tag);

        // Mine asymmetric BLAKE3-PoW and apply header XOR mask
        let difficulty = if (decay_class & 0x0F) >= 0x0C { 20 } else { POW_DIFFICULTY_MIN };
        seal_packet_with_pow(&mut raw, ctrl_plain, epoch_lsb_plain, difficulty, rng.next_u64());

        // Mark as seen locally so we don't re-ingest our own bounced frame
        let pkt = OuterPacket { raw };
        let sid = pkt.short_id();
        self.dtn.seen_cache.insert(sid);
        // Własna ramka czeka w outboxie na każde kolejne spotkanie (store-and-forward).
        self.outbox.insert(sid, (pkt, current_epoch_hour));
        Ok(raw)
    }

    /// Processes an incoming 254-byte frame from BLE 5.0 or Ultrasonic 19.5 kHz:
    /// - If addressed to us (O(1) oblivious tag hit), verifies Poly1305 and decrypts UTF-8 message.
    /// - Otherwise runs geometric TTL and stores in DTN buffer for automatic courier re-broadcast.
    pub fn receive_packet(
        &mut self,
        raw: &[u8],
        current_epoch_hour: u64,
        rng: &mut impl CryptoRngCore,
    ) -> ReceivedEvent {
        if self.indexed_epoch != Some(current_epoch_hour) {
            self.rebuild_tag_index(current_epoch_hour);
        }
        let decision = self.dtn.ingest_packet(raw, current_epoch_hour, rng);
        match decision {
            IngestDecision::DeliveredToLocalContact {
                contact_id,
                seq,
                epoch_hour,
            } => {
                let Ok(pkt) = OuterPacket::from_slice(raw) else {
                    return ReceivedEvent::Rejected { reason: "BAD_LEN" };
                };
                let Ok((ctrl, epoch_lsb)) = pkt.unmask_ctrl_and_epoch() else {
                    return ReceivedEvent::Rejected { reason: "BAD_HDR" };
                };
                let Some(session) = self.sessions.get(&contact_id) else {
                    return ReceivedEvent::Rejected { reason: "NO_SESSION" };
                };
                let sender_name = session.display_name.clone();
                let aad = pkt.build_aad_core(ctrl.to_u8(), epoch_lsb);
                let (mut aead_k, aead_n) =
                    derive_aead_key_nonce(&session.rx_enc_key, pkt.ephemeral_rep(), epoch_hour);
                let cipher = ChaCha20Poly1305::new(Key::from_slice(&aead_k));
                let dec = cipher.decrypt(
                    Nonce::from_slice(&aead_n),
                    Payload {
                        msg: &pkt.raw[48..254],
                        aad: &aad,
                    },
                );
                aead_k.zeroize();

                let Ok(plain_vec) = dec else {
                    return ReceivedEvent::Rejected { reason: "AEAD_FAIL" };
                };
                let Ok(plain_arr): Result<[u8; INNER_PLAINTEXT_SIZE], _> = plain_vec.try_into() else {
                    return ReceivedEvent::Rejected { reason: "PLAIN_LEN" };
                };
                let Ok(inner) = InnerPlaintext::decode(&plain_arr) else {
                    return ReceivedEvent::Rejected { reason: "INNER_HDR" };
                };
                let text = String::from_utf8_lossy(&inner.payload).to_string();
                self.advance_rx_window(contact_id, seq, current_epoch_hour);
                ReceivedEvent::DecryptedMessage {
                    contact_id,
                    sender_name,
                    seq,
                    text,
                    epoch_hour,
                }
            }
            IngestDecision::BufferedForRelay { sid, pow_bits } => {
                ReceivedEvent::BufferedForRelay { sid, pow_bits }
            }
            IngestDecision::DuplicateIgnored => ReceivedEvent::DuplicateIgnored,
            IngestDecision::DroppedGeometricDecay => ReceivedEvent::DroppedGeometricDecay,
            IngestDecision::RejectedInsufficientPow => ReceivedEvent::Rejected { reason: "LOW_POW" },
            IngestDecision::RejectedStaleEpoch => ReceivedEvent::Rejected { reason: "STALE_EPOCH" },
            _ => ReceivedEvent::Rejected { reason: "INVALID" },
        }
    }

    /// Selects the next buffered DTN courier packet (round-robin) for opportunistic re-broadcast
    /// during synchronized GNSS radio windows, pruning packets older than 72 hours.
    pub fn next_relay_packet(&mut self, current_epoch_hour: u64) -> Option<[u8; PACKET_SIZE]> {
        // Prune expired packets (> 72h)
        self.dtn.buffer.retain(|_, (pkt, _, _)| {
            pkt.unmask_ctrl_and_epoch()
                .ok()
                .and_then(|(_, lsb)| resolve_gnss_epoch(current_epoch_hour, lsb))
                .is_some()
        });
        if self.dtn.buffer.is_empty() {
            return None;
        }
        let keys: Vec<u64> = self.dtn.buffer.keys().copied().collect();
        let idx = self.relay_cursor % keys.len();
        self.relay_cursor = self.relay_cursor.wrapping_add(1);
        self.dtn.buffer.get(&keys[idx]).map(|(pkt, _, _)| pkt.raw)
    }

    /// Usuwa z outboxu i bufora DTN ramki starsze niż okno DTN (72 h).
    fn prune_expired(&mut self, current_epoch_hour: u64) {
        let fresh = |ep: u64| current_epoch_hour.saturating_sub(ep) <= MAX_DTN_AGE_HOURS;
        self.outbox.retain(|_, (_, ep)| fresh(*ep));
        self.dtn.buffer.retain(|_, (_, _, ep)| fresh(*ep));
    }

    /// Synchronizacja, krok 1: wszystkie znane mi SID (8 B LE każdy) — „tych mi nie wysyłaj”.
    pub fn sync_hello(&self) -> Vec<u8> {
        let mut sids: Vec<u64> = self.dtn.seen_cache.iter().copied().collect();
        sids.sort_unstable();
        sids.iter().flat_map(|s| s.to_le_bytes()).collect()
    }

    /// Synchronizacja, krok 2: ramki, których peer nie zna (najpierw własne, potem kurierskie),
    /// sklejone po 254 B.
    pub fn sync_offer(&mut self, peer_hello: &[u8], current_epoch_hour: u64) -> Vec<u8> {
        self.prune_expired(current_epoch_hour);
        let peer_known: HashSet<u64> = peer_hello
            .chunks_exact(8)
            .map(|c| u64::from_le_bytes(c.try_into().unwrap()))
            .collect();
        let own = self.outbox.iter().map(|(sid, (pkt, _))| (sid, pkt));
        let relay = self.dtn.buffer.iter().map(|(sid, (pkt, _, _))| (sid, pkt));
        own.chain(relay)
            .filter(|(sid, _)| !peer_known.contains(sid))
            .flat_map(|(_, pkt)| pkt.raw)
            .collect()
    }

    /// Skrót zbioru oferowanych ramek (outbox + bufor DTN) do beaconu BLE: peer łączy się
    /// tylko wtedy, gdy skrót zmienił się od ostatniej synchronizacji.
    pub fn inventory_digest(&self) -> u64 {
        let mut sids: Vec<u64> = self.outbox.keys().chain(self.dtn.buffer.keys()).copied().collect();
        sids.sort_unstable();
        let mut h = Hasher::new();
        h.update(b"AETHER_INVENTORY_v1");
        for sid in sids {
            h.update(&sid.to_le_bytes());
        }
        u64::from_le_bytes(h.finalize().as_bytes()[0..8].try_into().unwrap())
    }

    /// Stan silnika do trwałego zapisu (aplikacja trzyma go w jednym pliku zapisywanym atomowo):
    /// liczniki sesji, znane SID i outbox. Bez tego restart telefonu gubi niewysłane wiadomości,
    /// a doręczone wracają od peera jako „nowe” albo zapychają bufor kurierski.
    ///
    /// Format v1 (LE): `STATE_MAGIC` | u32 n × (u32 kontakt, u32 tx_next, u32 rx_next)
    /// | u32 n × u64 SID | u32 n × (u64 epoka, ramka 254 B). Klucze nie trafiają do pliku —
    /// po restarcie pochodzą z ponownego parowania z zapisanego hasła.
    pub fn export_state(&self) -> Vec<u8> {
        let mut out = STATE_MAGIC.to_vec();
        out.extend((self.sessions.len() as u32).to_le_bytes());
        for s in self.sessions.values() {
            for v in [s.contact_id, s.tx_tag_chain.next_seq, s.rx_next_seq] {
                out.extend(v.to_le_bytes());
            }
        }
        out.extend((self.dtn.seen_cache.len() as u32).to_le_bytes());
        for sid in &self.dtn.seen_cache {
            out.extend(sid.to_le_bytes());
        }
        out.extend((self.outbox.len() as u32).to_le_bytes());
        for (pkt, epoch) in self.outbox.values() {
            out.extend(epoch.to_le_bytes());
            out.extend(pkt.raw);
        }
        out
    }

    /// Odtwarza stan zapisany przez `export_state`. Kontakty muszą być już sparowane.
    /// Uszkodzony plik jest odrzucany w całości, zanim cokolwiek zmieni się w silniku.
    pub fn import_state(&mut self, blob: &[u8], current_epoch_hour: u64) -> Result<(), MessengerError> {
        let mut r = StateReader { buf: blob };
        if r.take(STATE_MAGIC.len())? != STATE_MAGIC {
            return Err(MessengerError::CorruptedState);
        }
        let counters = (0..r.u32()?)
            .map(|_| Ok((r.u32()?, r.u32()?, r.u32()?)))
            .collect::<Result<Vec<_>, MessengerError>>()?;
        let seen = (0..r.u32()?).map(|_| r.u64()).collect::<Result<Vec<_>, _>>()?;
        let outbox = (0..r.u32()?)
            .map(|_| {
                let epoch = r.u64()?;
                let pkt = OuterPacket::from_slice(r.take(PACKET_SIZE)?)
                    .map_err(|_| MessengerError::CorruptedState)?;
                Ok((epoch, pkt))
            })
            .collect::<Result<Vec<_>, MessengerError>>()?;
        if !r.buf.is_empty() {
            return Err(MessengerError::CorruptedState);
        }

        for (contact_id, tx_next_seq, rx_next_seq) in counters {
            self.restore_session_counters(contact_id, tx_next_seq, rx_next_seq, current_epoch_hour);
        }
        self.dtn.seen_cache.extend(seen);
        for (epoch, pkt) in outbox {
            let sid = pkt.short_id();
            self.dtn.seen_cache.insert(sid);
            self.outbox.insert(sid, (pkt, epoch));
        }
        self.prune_expired(current_epoch_hour);
        Ok(())
    }
}

/// Czytnik formatu `export_state`: każdy brakujący bajt oznacza uszkodzony plik.
struct StateReader<'a> {
    buf: &'a [u8],
}

impl<'a> StateReader<'a> {
    fn take(&mut self, n: usize) -> Result<&'a [u8], MessengerError> {
        if self.buf.len() < n {
            return Err(MessengerError::CorruptedState);
        }
        let (head, tail) = self.buf.split_at(n);
        self.buf = tail;
        Ok(head)
    }

    fn u32(&mut self) -> Result<u32, MessengerError> {
        Ok(u32::from_le_bytes(self.take(4)?.try_into().unwrap()))
    }

    fn u64(&mut self) -> Result<u64, MessengerError> {
        Ok(u64::from_le_bytes(self.take(8)?.try_into().unwrap()))
    }
}
