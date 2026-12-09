//! Testy regresyjne scenariuszy z realnego użycia dwóch telefonów (przegląd v0.4.0).
//! Uruchomienie: `cargo test --release -p aether-core --test field_regressions`

use aether_core::messenger::{AetherMessenger, ReceivedEvent};
use rand::rngs::StdRng;
use rand::SeedableRng;

const E0: u64 = 500_000;
const PASS: &str = "AETHER-TEST-2026";

/// Para sparowanych telefonów: A (inicjator) i B.
fn paired_pair(epoch: u64) -> (AetherMessenger, AetherMessenger) {
    let mut a = AetherMessenger::new(120);
    let mut b = AetherMessenger::new(120);
    a.pair_contact(1, "B", PASS, true, epoch);
    b.pair_contact(1, "A", PASS, false, epoch);
    (a, b)
}

fn assert_decrypted(ev: &ReceivedEvent, expected_text: &str, ctx: &str) {
    match ev {
        ReceivedEvent::DecryptedMessage { text, .. } => assert_eq!(text, expected_text, "{ctx}"),
        other => panic!("{ctx}: oczekiwano DecryptedMessage, jest {other:?}"),
    }
}

/// Scenariusz A: wiadomość wysłana wiele godzin po parowaniu / starcie serwisu.
#[test]
fn a_message_hours_after_pairing_is_decrypted() {
    let mut rng = StdRng::seed_from_u64(0xA0);
    for dh in [2u64, 6, 48, 71] {
        let (mut a, mut b) = paired_pair(E0);
        let pkt = a.compose_message_packet(1, "po godzinach", 0x08, E0 + dh, &mut rng).unwrap();
        let ev = b.receive_packet(&pkt, E0 + dh, &mut rng);
        assert_decrypted(&ev, "po godzinach", &format!("+{dh} h po parowaniu"));
    }
}

/// Scenariusz A': kurier dostarcza wiadomość 30 h po jej napisaniu (okno DTN to 72 h).
#[test]
fn a_courier_delivery_30h_later_is_decrypted() {
    let mut rng = StdRng::seed_from_u64(0xA1);
    let (mut a, mut b) = paired_pair(E0);
    let pkt = a.compose_message_packet(1, "stara", 0x08, E0, &mut rng).unwrap();
    let ev = b.receive_packet(&pkt, E0 + 30, &mut rng);
    assert_decrypted(&ev, "stara", "dostawa po 30 h");
}

/// Scenariusz B: więcej niż 64 wiadomości w jednej rozmowie.
#[test]
fn b_two_hundred_messages_in_order() {
    let mut rng = StdRng::seed_from_u64(0xB0);
    let (mut a, mut b) = paired_pair(E0);
    for n in 0..200 {
        let txt = format!("msg {n}");
        let pkt = a.compose_message_packet(1, &txt, 0x08, E0, &mut rng).unwrap();
        let ev = b.receive_packet(&pkt, E0, &mut rng);
        assert_decrypted(&ev, &txt, &format!("wiadomość nr {}", n + 1));
    }
}

/// Scenariusz B': DTN zmienia kolejność — 10 wiadomości dostarczonych od końca.
#[test]
fn b_out_of_order_delivery() {
    let mut rng = StdRng::seed_from_u64(0xB1);
    let (mut a, mut b) = paired_pair(E0);
    let pkts: Vec<_> = (0..10)
        .map(|n| a.compose_message_packet(1, &format!("m{n}"), 0x08, E0, &mut rng).unwrap())
        .collect();
    for (n, pkt) in pkts.iter().enumerate().rev() {
        let ev = b.receive_packet(pkt, E0, &mut rng);
        assert_decrypted(&ev, &format!("m{n}"), &format!("wiadomość m{n} poza kolejnością"));
    }
}

/// Scenariusz F: bufor DTN odbiorcy zapchany obcym ruchem nie może blokować wiadomości do niego.
#[test]
fn f_full_relay_buffer_does_not_block_own_messages() {
    let mut rng = StdRng::seed_from_u64(0xF0);
    let (mut a, mut b) = paired_pair(E0);
    let mut stranger = AetherMessenger::new(16);
    stranger.pair_contact(9, "obcy", "inne-haslo", true, E0);
    for _ in 0..2_000 {
        if b.dtn.buffer.len() >= 120 {
            break;
        }
        let p = stranger.compose_message_packet(9, "obcy ruch", 0x0F, E0, &mut rng).unwrap();
        b.receive_packet(&p, E0, &mut rng);
    }
    assert_eq!(b.dtn.buffer.len(), 120, "bufor B powinien być pełny");
    for n in 0..40 {
        let txt = format!("do B {n}");
        let pkt = a.compose_message_packet(1, &txt, 0x08, E0, &mut rng).unwrap();
        let ev = b.receive_packet(&pkt, E0, &mut rng);
        assert_decrypted(&ev, &txt, &format!("wiadomość {n} przy pełnym buforze"));
    }
}

/// Scenariusz E: restart aplikacji odbiorcy i nadawcy po 70 wiadomościach (liczniki z trwałego zapisu).
#[test]
fn e_restart_with_restored_counters() {
    let mut rng = StdRng::seed_from_u64(0xE0);
    let (mut a, mut b) = paired_pair(E0);
    for n in 0..70 {
        let pkt = a.compose_message_packet(1, &format!("m{n}"), 0x08, E0, &mut rng).unwrap();
        b.receive_packet(&pkt, E0, &mut rng);
    }
    let (a_tx, a_rx) = a.session_counters(1).unwrap();
    let (b_tx, b_rx) = b.session_counters(1).unwrap();
    assert_eq!((a_tx, b_rx), (70, 70));

    // Restart obu telefonów: parowanie z zapisanego hasła + odtworzenie liczników.
    let mut a2 = AetherMessenger::new(120);
    a2.pair_contact(1, "B", PASS, true, E0 + 1);
    a2.restore_session_counters(1, a_tx, a_rx, E0 + 1);
    let mut b2 = AetherMessenger::new(120);
    b2.pair_contact(1, "A", PASS, false, E0 + 1);
    b2.restore_session_counters(1, b_tx, b_rx, E0 + 1);

    let pkt = a2.compose_message_packet(1, "po restarcie", 0x08, E0 + 1, &mut rng).unwrap();
    match b2.receive_packet(&pkt, E0 + 1, &mut rng) {
        ReceivedEvent::DecryptedMessage { seq, text, .. } => {
            assert_eq!(text, "po restarcie");
            assert_eq!(seq, 70, "nadawca nie może po restarcie zacząć od seq 0");
        }
        other => panic!("po restarcie: oczekiwano DecryptedMessage, jest {other:?}"),
    }
}

/// Połowa spotkania (kierunek src → dst): hello odbiorcy → oferta nadawcy → ingest u odbiorcy.
/// Zwraca zdarzenia odbiorcy `dst` dla ramek otrzymanych od `src`.
fn meet(src: &mut AetherMessenger, dst: &mut AetherMessenger, epoch: u64, rng: &mut StdRng) -> Vec<ReceivedEvent> {
    let dst_hello = dst.sync_hello();
    let offer = src.sync_offer(&dst_hello, epoch);
    assert_eq!(offer.len() % 254, 0, "oferta musi składać się z pełnych ramek 254 B");
    offer.chunks_exact(254).map(|f| dst.receive_packet(f, epoch, rng)).collect()
}

/// Kurier C bez kluczy przenosi 3 wiadomości od A do B, które nigdy się nie spotkały.
#[test]
fn dtn_courier_sync_delivers_and_does_not_resend() {
    let mut rng = StdRng::seed_from_u64(0xD0);
    let (mut a, mut b) = paired_pair(E0);
    let mut c = AetherMessenger::new(120);

    let empty_digest = c.inventory_digest();
    for n in 0..3 {
        a.compose_message_packet(1, &format!("przez kuriera {n}"), 0x0F, E0, &mut rng).unwrap();
    }
    assert_ne!(a.inventory_digest(), empty_digest, "outbox A musi zmienić digest beaconu");

    // Spotkanie A–C: C buforuje ślepo (decay 0x0F przepuszcza ~98.5%).
    let at_c = meet(&mut a, &mut c, E0, &mut rng);
    assert_eq!(at_c.len(), 3);
    let buffered = at_c.iter().filter(|e| matches!(e, ReceivedEvent::BufferedForRelay { .. })).count();
    assert!(buffered >= 2, "kurier powinien zbuforować wiadomości, zbuforował {buffered}");

    // Ponowne spotkanie A–C: nic nowego do wysłania.
    assert!(a.sync_offer(&c.sync_hello(), E0).is_empty(), "znane ramki nie mogą być wysyłane ponownie");

    // Dwie godziny później C spotyka B.
    let at_b = meet(&mut c, &mut b, E0 + 2, &mut rng);
    let delivered = at_b.iter().filter(|e| matches!(e, ReceivedEvent::DecryptedMessage { .. })).count();
    assert_eq!(delivered, buffered, "B musi odszyfrować wszystko, co przyniósł kurier");
    assert!(c.sync_offer(&b.sync_hello(), E0 + 2).is_empty(), "B zna już wszystkie ramki kuriera");
}

/// Scenariusz G: restart / aktualizacja aplikacji między spotkaniami. Stan silnika (liczniki,
/// znane SID, outbox) wraca z jednego zapisu: niewysłana wiadomość nie ginie, a doręczone
/// nie są pokazywane drugi raz ani buforowane jako cudze.
#[test]
fn g_restart_keeps_outbox_and_does_not_redeliver() {
    let mut rng = StdRng::seed_from_u64(0x60);
    let (mut a, mut b) = paired_pair(E0);
    for n in 0..2 {
        a.compose_message_packet(1, &format!("przed restartem {n}"), 0x08, E0, &mut rng).unwrap();
    }
    let first = meet(&mut a, &mut b, E0, &mut rng);
    assert_eq!(first.iter().filter(|e| matches!(e, ReceivedEvent::DecryptedMessage { .. })).count(), 2);
    a.compose_message_packet(1, "czeka w outboxie", 0x08, E0, &mut rng).unwrap();

    // Restart obu telefonów: parowanie z zapisanego hasła + stan z pliku.
    let (a_state, b_state) = (a.export_state(), b.export_state());
    let (mut a2, mut b2) = paired_pair(E0 + 1);
    a2.import_state(&a_state, E0 + 1).expect("stan A");
    b2.import_state(&b_state, E0 + 1).expect("stan B");

    let after = meet(&mut a2, &mut b2, E0 + 1, &mut rng);
    assert_eq!(after.len(), 1, "B zna już dwie pierwsze ramki — A wysyła tylko zaległą");
    assert_decrypted(&after[0], "czeka w outboxie", "zaległa wiadomość po restarcie");
    assert_eq!(b2.dtn.buffer.len(), 0, "własne wiadomości nie mogą trafić do bufora kurierskiego");

    let pkt = a2.compose_message_packet(1, "nowa", 0x08, E0 + 1, &mut rng).unwrap();
    match b2.receive_packet(&pkt, E0 + 1, &mut rng) {
        ReceivedEvent::DecryptedMessage { seq, .. } => assert_eq!(seq, 3, "licznik nadawcy wraca z zapisu"),
        other => panic!("nowa po restarcie: {other:?}"),
    }
}

/// Uszkodzony lub obcy plik stanu jest odrzucany bez paniki i bez zmiany silnika.
#[test]
fn g_corrupted_state_is_rejected() {
    let (mut a, _) = paired_pair(E0);
    let good = a.export_state();
    assert!(a.import_state(&good[..good.len() - 1], E0).is_err());
    assert!(a.import_state(b"not a state", E0).is_err());
    assert!(a.import_state(&[], E0).is_err());
}
