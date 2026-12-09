# AETHER — plan naprawczy po przeglądzie v0.4.0

Źródło: przegląd z 2026-12-09. Każdy błąd poniżej został odtworzony testem (scenariusz → oczekiwane vs faktyczne).

## Przegląd (zrobione)
- [x] Przeczytane wszystkie 41 plików (Rust core, FFI/JNI, Kotlin, symulatory, CI)
- [x] `cargo test --test rfc_compliance` → 8/8 OK (testują matematykę w izolacji, nie scenariusze z życia)
- [x] CI: ostatni build APK zielony (13dcd0e) — problem jest w zachowaniu w czasie działania, nie w kompilacji
- [x] Reprodukcje błędów rdzenia (A–F), modemu (H, okno nasłuchu) i dystynktorów „białego szumu” (2a, 2b)

## Faza 0 — dwa telefony obok siebie wymieniają wiadomości (cel: 1–2 tygodnie)
Kryterium akceptacji: 100 wiadomości A→B i B→A, telefony 10 m od siebie, ekran WYŁĄCZONY, ≥ 95% doręczeń w ≤ 60 s.

- [ ] Test reprodukcyjny w `crates/aether-core/tests/` dla scenariuszy A–F (najpierw czerwony, potem zielony)
- [ ] A: okno tagów `[E-24, E+1]` liczone tylko przy parowaniu (`messenger.rs` `pair_contact`/`precompute_rx_tags`) → przesuwne okno odświeżane co godzinę
- [ ] B/E: lookahead = 64 i brak zapisu `next_seq` → okno przesuwne po ostatnim odebranym `seq` + trwały zapis liczników TX/RX
- [ ] C: przełącznik „Telefon A” domyślnie włączony na obu telefonach (`MainActivity.kt` `showPairingDialog`) → rola wyznaczana deterministycznie (np. porównanie kluczy publicznych z QR)
- [ ] F: wymagany PoW zależny od zapełnienia bufora odrzuca własne wiadomości (37/40) → dla wiadomości z trafionym tagiem nie podnosić progu
- [ ] BLE: AD = 256 B (> 251 B jednego AUX_ADV_IND) → mała ramka odkrywcza w reklamie + transfer danych po połączeniu (L2CAP CoC / GATT)
- [ ] BLE: usunąć harmonogram slotów GNSS; ciągła reklama sterowana przez kontroler + skan `SCAN_MODE_LOW_POWER` z filtrem sprzętowym (stały identyfikator usługi)
- [ ] BLE: obsłużyć `onAdvertisingSetStarted` / `onScanFailed` i logować błędy (dziś każda awaria jest cicha)
- [ ] BLE: reklamować na 1M PHY (Coded tylko jako dodatkowy zestaw) — telefon bez Coded PHY dziś nie słyszy telefonu z Coded
- [ ] Android: brak uprawnień → `startForeground` rzuca wyjątek; `engine.close()` przed `scope.cancel()` w `onDestroy` (ryzyko use-after-free)

## Faza 1 — telefon w kieszeni jako kurier DTN
Kryterium: 3 telefony (A, kurier C, B), C przenosi wiadomość między A i B, które nigdy się nie spotkały; wszystkie z wyłączonym ekranem.

- [ ] Wymiana zbiorów przy spotkaniu: Minisketch (już jest w rdzeniu, dziś nieużywany) + transfer hurtowy po L2CAP
- [ ] Role energetyczne: telefon ładowany (auto, powerbank) = agresywny przekaźnik; niska bateria = tylko odbiór
- [ ] Symulator modelujący faktycznie zaimplementowany protokół (dziś zakłada 22 pakiety w obie strony na spotkanie)

## Faza 2 — zasięg poza „kilkadziesiąt metrów”
- [ ] Most BLE ↔ LoRa (węzły ESP32 + SX1262, ekosystem Meshtastic/Reticulum); ramka 254 B ≈ limit LoRa 255 B
- [ ] Stałe „skrzynki kontaktowe” (ESP32 + powerbank) w schronach/sklepach jako zawsze włączone bufory DTN

## Odłożone / do decyzji
- [ ] Ultradźwięki: dekoder nie śledzi rozjazdu zegarów próbkowania (≥ 20 ppm → błąd); sensowne co najwyżej do parowania na < 1 m — do decyzji, czy w ogóle utrzymywać
- [ ] „Biały szum”: obalone dwoma dystynktorami (publiczna weryfikacja PoW; reprezentanty Elligator zawsze w podgrupie pierwszego rzędu) — usunąć z README albo przeprojektować
- [ ] README: usunąć odwołania do nieistniejących `formal/aether_pqxdh.pv` i `docs/` RFC; oznaczyć PQXDH/rANS/barter jako „niepodłączone”
