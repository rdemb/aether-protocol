# AETHER — plan naprawczy po przeglądzie v0.4.0

Źródło: przegląd z 2026-12-09. Każdy błąd poniżej został odtworzony testem (scenariusz → oczekiwane vs faktyczne).

## Przegląd (zrobione)
- [x] Przeczytane wszystkie 41 plików (Rust core, FFI/JNI, Kotlin, symulatory, CI)
- [x] `cargo test --test rfc_compliance` → 8/8 OK (testują matematykę w izolacji, nie scenariusze z życia)
- [x] CI: ostatni build APK zielony (13dcd0e) — problem jest w zachowaniu w czasie działania, nie w kompilacji
- [x] Reprodukcje błędów rdzenia (A–F), modemu (H, okno nasłuchu) i dystynktorów „białego szumu” (2a, 2b)

## Faza 0 — dwa telefony obok siebie wymieniają wiadomości (cel: 1–2 tygodnie)
Kryterium akceptacji: 100 wiadomości A→B i B→A, telefony 10 m od siebie, ekran WYŁĄCZONY, ≥ 95% doręczeń w ≤ 60 s.

### 0a. Rdzeń Rust (weryfikowalny tutaj, `cargo test`)
- [x] Testy regresyjne w `crates/aether-core/tests/field_regressions.rs` dla A, B, E, F + wymiana DTN przez kuriera (najpierw czerwone) — 7/7 zielone
- [x] A+B: okno tagów liczone raz przy parowaniu → przesuwne okno `seq ∈ [hi+1-32, hi+1+64)` × epoki `[now-72h, now+1h]`, przebudowa przy zmianie epoki i po każdym odebraniu
- [x] E: liczniki `tx_next_seq` / `rx_next_seq` eksportowane i odtwarzane po restarcie (`session_counters` / `restore_session_counters`)
- [x] F: dla ramki z trafionym tagiem próg PoW bez dopłaty za zapełnienie bufora
- [x] Outbox własnych wiadomości (do 72 h) + synchronizacja przy spotkaniu: `sync_hello` (znane SID) → `sync_offer` (czego peer nie ma) → `inventory_digest` do beaconu
- [x] CI uruchamia wszystkie testy `aether-core`, nie tylko `rfc_compliance` (run 48381745181: 7 + 8 testów zielonych)

### 0b. Transport Android (weryfikacja: CI + test na 2 telefonach)
Stan: kod napisany i skompilowany w CI (run 48381745181, a9ad715: Kotlin bez ostrzeżeń, APK 3,9 MB jako artefakt). Pozycje zachowania radia odhaczam dopiero po teście na telefonach.
- [ ] Beacon: zwykła reklama BLE (31 B, 1M PHY, działa na każdym telefonie) z ID producenta 0xFFFF + magic `AE` → sprzętowy `ScanFilter`, skan przy wyłączonym ekranie
- [ ] Jeden ciągły skan (`LOW_POWER` / `LOW_LATENCY` przy otwartej aplikacji) — bez restartów co slot, więc bez limitu 5/30 s
- [ ] Transfer: L2CAP CoC (`listenUsingInsecureL2capChannel`), inicjuje strona z mniejszym nonce, sesja tylko gdy zmienił się digest
- [x] Usunięcie `GnssSlotScheduler` (błąd wieku fixu GPS) i `BleFrameFolder` (ramka 256 B); epoka z zegara systemowego
- [ ] Obsługa i logowanie `onAdvertisingSetStarted` / `onScanFailed` / błędów L2CAP (tag logcat: `AETHER`)
- [x] C: rola A/B wybierana jawnie w dialogu (brak domyślnej), rola widoczna w pasku stanu
- [x] Uprawnienia: `BLUETOOTH_CONNECT`, start serwisu tylko po nadaniu uprawnień; `onDestroy`: `scope.cancel()` przed `engine.close()`
- [x] minSdk 26 → 29 (L2CAP CoC wymaga Androida 10)
- [ ] Najpierw goły test transportu (rada Neona): wiadomość testowa między telefonami + logcat, dopiero potem pełny scenariusz akceptacyjny

### 0c. Iteracja 2 — po pierwszym teście w terenie (2026-12-09)
Legenda: `[~]` = kod gotowy i skompilowany w CI (run 48390674836, Kotlin bez ostrzeżeń), czeka na potwierdzenie na telefonach.
Wynik testu: 2 wiadomości A→B doszły („c”, „co tam?”), kolejne nie. B: `Synchronizacje: 5`, A: `Synchronizacje: 0`.
Wniosek: wymiana kończy się sukcesem tylko po jednej stronie → druga traci potwierdzenie i **odrzuca to, co dostała** (B→A nie działałoby wcale).
- [~] Wyścig przy zamykaniu L2CAP: `close()` porzuca niewysłane „done” → ramki peera przyjmowane od razu po odbiorze oferty, zamknięcie dopiero po `LINGER_MS`
- [~] Wyłączenie Bluetooth (np. tryb samolotowy) zabija radio, a UI dalej pokazuje „Beacon ON • Skan ON” → nasłuch `ACTION_STATE_CHANGED`, stop/start radia, prawdziwa telemetria
- [~] Log diagnostyczny w aplikacji (przycisk LOG + kopiuj) — testy bez komputera
- [~] Status „Przekazano ✓” u nadawcy po potwierdzonej wymianie (dziś wszystko wisi na „czeka na spotkanie”)
- [~] Ekran wyłączony: tryb ECO = `BALANCED` (przy zgaszonym ekranie AOSP schodzi z `LOW_POWER` do 512 ms / 10,24 s, z `BALANCED` do 183/730 ms), `PARTIAL_WAKE_LOCK` na czas sesji, prośba o wyjątek od optymalizacji baterii
- [x] Trwały stan silnika (liczniki + znane SID + outbox) w jednym pliku atomowym: restart/aktualizacja nie gubi niewysłanych wiadomości i nie pokazuje doręczonych drugi raz (test regresyjny w Rust)
- [x] Stały klucz debug w repo → kolejne APK instalują się jako aktualizacja, bez odinstalowania i ponownego parowania (CI run 48391493547: certyfikat APK SHA-256 `a2c97371…2863ec8` = klucz z repo)

## Faza 1 — telefon w kieszeni jako kurier DTN
Kryterium: 3 telefony (A, kurier C, B), C przenosi wiadomość między A i B, które nigdy się nie spotkały; wszystkie z wyłączonym ekranem.

- [ ] Wymiana zbiorów przy spotkaniu: Minisketch (już jest w rdzeniu, dziś nieużywany) + transfer hurtowy po L2CAP
- [ ] Role energetyczne: telefon ładowany (auto, powerbank) = agresywny przekaźnik; niska bateria = tylko odbiór
- [ ] Symulator modelujący faktycznie zaimplementowany protokół (dziś zakłada 22 pakiety w obie strony na spotkanie)
- [ ] Skalowanie synchronizacji (Carbon/Neon, red-team 2026-12-09): `hello` to płaska lista SID (8 B każdy) i rośnie bez końca → Minisketch/IBLT; `seen_cache` bez limitu → wygaszanie po 73 h
- [ ] 10+ telefonów: losowy rozrzut zapasu 15 s (dziś wszyscy uderzają w tej samej sekundzie), kolejka połączeń (kontroler prowadzi jedno `LE_Create_Connection` naraz)
- [ ] Trwały bufor kurierski (dziś w pamięci — restart telefonu-kuriera gubi cudze wiadomości) + historia czatu na dysku
- [ ] Przeżycie restartu procesu: skan z `PendingIntent` (system budzi aplikację przy trafieniu filtra) + start po `BOOT_COMPLETED`; instrukcja „Autostart / bez ograniczeń baterii” dla Xiaomi/Huawei/Samsung
- [ ] Potwierdzenie doręczenia end-to-end (odbiorca odsyła ACK) — dziś „Przekazano ✓” znaczy tylko „jest u telefonu w zasięgu”

- [ ] Wybór kurierów wg „entropii spotkań” (pomysł Neona ≈ PRoPHET): więcej kopii dla węzłów, które mijają wielu ludzi
- [ ] Parowanie przez QR (klucz 256-bit zamiast hasła; rola A/B rozstrzygana przez to, kto pokazuje kod)
- [ ] Wiadomość „sealed box” do klucza X25519 odbiorcy (pomysł Carbona) — wykorzystuje efemeryczny klucz, który dziś jest generowany i wyrzucany

## Faza 2 — zasięg poza „kilkadziesiąt metrów”
- [ ] Prawo: modele są **sprzeczne** co do PMR446 (Carbon: dane dozwolone w trybie bezpośrednim; Neon: analogowe PMR446 = tylko mowa wg ECC/DEC/(15)05) → sprawdzić w tekście źródłowym przed jakimkolwiek testem. Oba zgodne: przekaźnik bezobsługowy na PMR446 = nielegalny
- [ ] CB 27 MHz (PR27): wg obu modeli rozporządzenie nie zakazuje danych (do weryfikacji w Dz.U.); w Polsce CB jest powszechne (kierowcy) → realny kandydat na most 5–15 km
- [ ] Most akustyczny do krótkofalówki PMR446 (pomysł obu modeli; sprawdzone w praktyce przez APRS/AFSK): modem w paśmie mowy ~1–3 kHz z odzyskiwaniem zegara; realnie 1–3 km w mieście; do sprawdzenia legalność transmisji danych na PMR446 (UKE)
- [ ] Most BLE ↔ LoRa (węzły ESP32 + SX1262, ekosystem Meshtastic/Reticulum); ramka 254 B ≈ limit LoRa 255 B
- [ ] Stałe „skrzynki kontaktowe” (ESP32 + powerbank) w schronach/sklepach jako zawsze włączone bufory DTN

## Faza 3 — adopcja
- [ ] Rozsiewanie APK offline: `LocalOnlyHotspot` + serwer HTTP z `applicationInfo.sourceDir` + kod QR (pomysł Carbona); alternatywnie Quick Share
- [ ] Zmierzyć pasmo audio na realnych telefonach testem sweep 1–22 kHz (pomysł Neona) zanim zapadnie decyzja o ultradźwiękach

## Odłożone / do decyzji
- [ ] Ultradźwięki: dekoder nie śledzi rozjazdu zegarów próbkowania (≥ 20 ppm → błąd); sensowne co najwyżej do parowania na < 1 m — do decyzji, czy w ogóle utrzymywać
- [ ] „Biały szum”: obalone dwoma dystynktorami (publiczna weryfikacja PoW; reprezentanty Elligator zawsze w podgrupie pierwszego rzędu) — usunąć z README albo przeprojektować
- [ ] README: usunąć odwołania do nieistniejących `formal/aether_pqxdh.pv` i `docs/` RFC; oznaczyć PQXDH/rANS/barter jako „niepodłączone”
