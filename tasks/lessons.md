# AETHER — wnioski (żeby nie powtarzać błędów)

## 2026-12-09 — pierwszy test na dwóch telefonach

1. **`BluetoothSocket.close()` porzuca dane, których stos BT jeszcze nie wysłał.**
   Objaw: B `Synchronizacje: 5`, A `Synchronizacje: 0` — wymiana udawała się tylko po jednej stronie.
   Zasada: dane od peera przyjmuj **od razu po odebraniu**, nie po handshake'u zamknięcia;
   zamykaj gniazdo dopiero po krótkim `LINGER`. Doręczenie nigdy nie może zależeć od ostatniego pakietu.

2. **Telemetria w UI musi odczytywać stan rzeczywisty, nie flagi ustawione raz przy starcie.**
   „Beacon ON • Skan ON” było widoczne także po wyłączeniu Bluetooth (tryb samolotowy).
   Zasada: każdy zasób radia ma obsługę zdarzenia „zniknął” (`ACTION_STATE_CHANGED`) i ponowny start.

3. **Test terenowy = użytkownik bez komputera.**
   Zasada: od pierwszej wersji testowej diagnostyka jest w aplikacji (log do skopiowania),
   a nie tylko w logcat.

4. **Porównuj liczniki obu stron.** Asymetria (sukces po jednej stronie, porażka po drugiej)
   to najszybszy sygnał błędu w protokole dwustronnym — warto ją pokazywać w UI.

5. **Stan, który ma przetrwać restart, zapisuj razem i atomowo.** Osobne zapisy liczników
   (SharedPreferences) i reszty stanu rozjeżdżają się przy awarii; jeden plik `AtomicFile` nie.
