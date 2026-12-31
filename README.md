# Homedroid Config

Aplikacja Android dla zrootowanego telefonu (Redmi Note 8 Pro `begonia`, LineageOS), który pracuje 24/7 jako serwer [Homedroid](https://github.com/sudiptacmd/homedroid). Prowadzi przez trzy kroki:

1. **Homedroid:** pobiera najnowsze wydanie z GitHuba, sprawdza SHA-256 i instaluje. Potem pilnuje portów Mosquitto (18830) i Home Assistanta (8123).
2. **Battery Guard 40–70%:** trzyma baterię między progami i wstrzymuje ładowanie przy przegrzaniu.
3. **Urządzenia:** skanuje sieć, testuje konta, konfiguruje gniazdka Tasmota i tworzy pliki dla Home Assistanta.

Minimalny Android to 8.0. APK zawiera kod natywny tylko dla `arm64-v8a`.

## Pobranie APK

Podpisany APK jest w **Releases** (`homedroid-config-release.apk`). Następne wersje aplikacja instaluje sama.

Każdy push buduje też artefakt w zakładce Actions. Tamta wersja debug ma za każdym razem inny podpis, więc nie zaktualizuje zainstalowanej aplikacji.

Wydania powstają, gdy w Settings → Secrets and variables → Actions jest klucz podpisu. We własnym forku zmień też `CERT_SHA256` w workflow na odcisk swojego certyfikatu:

| Sekret | Zawartość |
|---|---|
| `KEYSTORE_BASE64` | plik `.jks` zakodowany przez `base64 -w0` |
| `KEYSTORE_PASSWORD` | hasło magazynu (domyślnie `android`) |
| `KEY_ALIAS` | alias klucza (domyślnie `androiddebugkey`) |
| `KEY_PASSWORD` | hasło klucza (domyślnie `android`) |

Klucz utworzysz poleceniem:

```sh
keytool -genkeypair -v -keystore release.jks -alias homedroid -keyalg RSA -keysize 4096 -validity 10000
```

## Pierwsze uruchomienie

1. Zainstaluj APK i otwórz aplikację. Gdy Magisk zapyta o uprawnienie, wybierz „Przyznaj”. W KernelSU i APatch włącz aplikację na liście superużytkownika w menedżerze.
2. **Krok 1:** naciśnij „Zainstaluj Homedroida”, a potem „Wyłącz optymalizację”. W Homedroidzie włącz System → Root i zainstaluj moduły Eclipse Mosquitto oraz Home Assistant. Login i hasło brokera są w Mosquitto → Manage; wpisz je w zakładce Konta.
3. **Krok 2:** w zakładce Bateria podłącz ładowarkę i naciśnij „Sprawdź i ustaw wszystko”. Aplikacja zabezpieczy Homedroida przed zamykaniem, wyłączy inne programy od ładowania, sprawdzi węzły jądra i włączy oba strażniki.
4. **Krok 3:** na ekranie Start naciśnij „Skonfiguruj automatycznie”, wklej login i hasło Mosquitto oraz token Home Assistanta i uruchom konfigurację.

## Automatyczna konfiguracja

Jeden przycisk sprawdza Mosquitto i Home Assistanta, skanuje sieć, a potem:

- przełącza gniazdka Tasmota na Mosquitto w telefonie; wcześniej zapisuje kopię ich ustawień,
- włącza LAN Control w lampach Yeelight, jeśli połączono konto Xiaomi Home (potrzebny jest token lampy),
- dodaje w Home Assistancie integracje MQTT, Tasmota i Yeelight; token musi należeć do administratora.

Tuya, Xiaomi, Tapo i EZVIZ wymagają zalogowania się w Home Assistancie, więc aplikacja podaje tylko następny krok.

Gdy skan pominie urządzenie, wpisz jego adres w polu „Brakuje urządzenia?”. Aplikacja je doda albo wyjaśni, dlaczego nie odpowiada.

Tryb Dry-Run (Start → ikona zębatki) symuluje zmiany bez ich wykonywania. Można go też zaproponować z komputera; aplikacja poprosi o potwierdzenie:

```sh
adb shell am start -n app.homeserver.configurator/.MainActivity --ez dry_run true
```

## Jak działa Battery Guard

Decyzje mają stałą kolejność: błąd odczytu, bateria poniżej 35%, przegrzanie, wybór ręczny, progi START i STOP. Dwie pierwsze sytuacje zawsze włączają ładowanie, **także gdy bateria jest gorąca**. Przed skrajną temperaturą chroni wtedy tylko sterownik ładowania w jądrze.

W trybie Auto strażnik próbuje kolejno węzła jądra, gniazdka Tasmota i webhooka HA. Po każdej próbie mierzy prąd. Kierunek prądu poznaje z historii poziomu baterii, bo status zgłaszany przez system bywa fałszywy. Gdy zanik prądu albo przełożenie kabla włączy ładowanie w trakcie pauzy, strażnik wstrzymuje je ponownie. Jeśli ładowanie nie ustało, cofa zmianę i przechodzi dalej.

Węzeł jądra jest używany dopiero, gdy w teście zatrzymał ładowanie **i** je wznowił. Jeśli później zawiedzie przy wznawianiu, aplikacja go odrzuca. Przycisk „Testuj przełącznik kernela” sprawdza wszystkie od nowa. Wznowienie też jest sprawdzane pomiarem. Jeśli po około 30 sekundach bateria nadal się nie ładuje albo jej poziom spada mimo statusu „ładuje”, strażnik wymusza ładowanie na wszystkich dostępnych sposobach i ponawia to co minutę. Po 3 minutach bez skutku pokazuje głośne powiadomienie. Gdy bateria spadnie do 20% albo 3,7 V mimo podłączonej ładowarki i 10 minut ponawiania, uruchamia telefon ponownie (najwyżej raz na 6 godzin; można to wyłączyć). Przyczynę pomaga znaleźć **Bateria → Diagnoza → Zdiagnozuj i skopiuj raport**: przez około 2 minuty mierzy prąd przy każdym przełączniku, zostawia je tak, jak je zastała, i porównuje poziom z prądem z ostatnich 12 godzin. Sam raport, bez pomiarów, daje **Dziennik → Wyślij raport**; raport nie zawiera haseł ani adresów.

Przy pełnej baterii pomiary bywają przypadkowe, dlatego trzy rzeczy dzieją się same, już po ustawieniu:

- **Schodzenie do progu.** Część przełączników zostawia telefon na zasilaniu z ładowarki i bateria stoi na 100%. Strażnik szuka wtedy drugiego węzła, który przełączy telefon na baterię, i oddaje go po osiągnięciu progu STOP.
  Schodzenie kończy się też, gdy napięcie albo zmierzony ubytek ładunku pokaże, że bateria oddała już swoje.
- **Test przy 90%.** Wszystkie przełączniki są sprawdzane drugi raz, gdy prąd jest już jednoznaczny. Pierwszeństwo ma ten, przy którym bateria podczas pauzy odpoczywa.
- **Codzienna próba.** Raz na dobę, w trakcie pauzy i między 45% a 90%, strażnik na chwilę włącza ładowanie i sprawdza, czy prąd wraca. Gdy nie wraca, wymusza go, a w razie niepowodzenia ostrzega i powtarza próbę co godzinę.

Licznik procentów potrafi się zaciąć (na `begonia` stał na 100% mimo ładowania prądem 1 A). Dlatego strażnik sprawdza też napięcie: poniżej 3,75 V bez obciążenia włącza ładowanie, cokolwiek pokazują procenty. Gdy procenty wyraźnie przeczą napięciu, aplikacja pokazuje poziom oszacowany („ok. 85%”), także na wykresie i w raporcie. Według tego poziomu działają wtedy także progi START i STOP. Na układach MediaTek napięcie i prąd czyta przez root wprost z układu pomiarowego, bo Android potrafi podać napięcie sprzed kilku minut (różnica do 0,3 V). Bez tego pomiaru liczy się tylko napięcie po długim spoczynku. Restart telefonu zwykle tego nie naprawia.

Ekran i raport pokazują prąd ze znakiem: plus ładuje, minus rozładowuje, bez względu na to, jak oznacza go jądro.

Ładowanie wraca przy zatrzymaniu usługi, po restarcie telefonu i po aktualizacji aplikacji. Gdy proces zostanie zabity podczas pauzy na węźle jądra, osobny skrypt roota przywraca ładowanie po około 3 minutach. Dla gniazdka i webhooka takiego skryptu nie ma: tam ładowanie wraca, gdy system ponownie uruchomi usługę.

Moduł **ACC** w Magisku i „Kontrola ładowania” w LineageOS też sterują ładowaniem. Nie używaj ich razem ze strażnikiem: aplikacja je wykrywa i ostrzega w zakładce Bateria.

## Pilnowanie serwera

Przełącznik „Pilnuj serwera” na ekranie Start działa także przy wyłączonym strażniku baterii i wymaga roota. Bez strażnika aplikacja nie steruje ładowaniem, tylko zapisuje poziom, prąd i zmiany przełączników zrobione przez inny program. Co minutę sprawdza trzy rzeczy:

- **Homedroid zniknął** na 3 minuty: aplikacja uruchamia go ponownie.
- **Home Assistant milczy** przez 10 minut (30 minut przy pierwszym starcie): aplikacja kończy jego proces, a Homedroid uruchamia nowy. Najwyżej raz na godzinę.
- **Home Assistant ma nową wersję**: po 10 minutach pracy dostaje drugi start. Pierwszy podmienia biblioteki w trakcie działania i część integracji się wtedy nie ładuje (`Version mismatch: cffi`).

Modułu wyłączonego w Homedroidzie aplikacja nie rusza. Homedroida zatrzymanego na dłużej może uruchomić ponownie, więc wcześniej wyłącz przełącznik.

## Aktualizacje aplikacji

Dwa razy na dobę aplikacja sprawdza wydania w tym repozytorium. Nowszą wersję pobiera, porównuje sumę SHA-256 i instaluje po cichu przez roota; bez roota użyj **Start → ikona zębatki → Aktualizacje aplikacji → Sprawdź teraz**. System odrzuci plik podpisany innym kluczem. Automat można wyłączyć przełącznikiem.

Wydanie powstaje samo, gdy na głównej gałęzi pojawi się nowy `versionName` (podnieś też `versionCode`) i przejdą testy. Wymaga to jednorazowego dodania sekretu Actions `KEYSTORE_BASE64` z kluczem podpisu. Klucza nie wolno umieszczać w repozytorium ani zgubić: bez niego nie da się aktualizować zainstalowanej aplikacji.

## Co jest sprawdzone, a co nie

Testy automatyczne obejmują wybór i weryfikację APK, logikę strażnika, protokoły urządzeń, generator YAML i otwarcie każdego ekranu. Strażnik baterii działa na jednym telefonie `begonia`; schodzenie do progu, test przy 90% i codzienna próba są na razie sprawdzone tylko testami automatycznymi. Szczególnej uwagi wymagają:

- **Węzły jądra.** Lista pochodzi z różnych urządzeń MediaTek i Qualcomm. Nie wiadomo, który działa na Twoim jądrze; po to jest test w aplikacji. Jeśli żaden nie zadziała, użyj gniazdka Tasmota.
- **Xiaomi.** Logowanie odbywa się na stronie Xiaomi, ale lista urządzeń i tokeny pochodzą z nieoficjalnego API Mi Home. Xiaomi może je zmienić bez zapowiedzi.
- **EZVIZ, TP-Link, ILIFEHOME.** Nie mają publicznego API do sprawdzenia konta. Aplikacja testuje lokalny obraz RTSP lub obecność w sieci, a dane konta przechowuje do wpisania w HA.
- **Automatyczna konfiguracja.** Dodawanie integracji używa tego samego API co strona Home Assistanta. Nie jest ono opisane jako publiczne, więc po aktualizacji HA może wymagać poprawki. LAN Control włącza polecenie znane z python-miio; nowsze lampy mogą je odrzucić.
- **Adresy MAC.** Od Androida 10 odczyt wymaga roota. Bez niego producent części urządzeń pozostanie nieznany.

## Dane i bezpieczeństwo

Hasła, tokeny i klucze są szyfrowane kluczem z Android Keystore. Dziennik je maskuje, a do Logcata nic nie trafia. Aplikacja łączy się z internetem tylko w celu pobrania Homedroida i własnych aktualizacji z GitHuba oraz logowania do Tuya i Xiaomi, gdy sam je uruchomisz.

Plik `ha_onboarding_bundle.yaml` domyślnie nie zawiera sekretów. Kopia ustawień jest szyfrowana Twoim hasłem (AES-256-GCM).

Gdy telefon dostanie nowy adres IP, działający strażnik w kilka minut poda go gniazdkom Tasmota, które korzystały z Mosquitto w telefonie. Mimo to zarezerwuj telefonowi stały adres w routerze.

Tasmota i ONVIF używają zwykłego HTTP, więc hasła gniazdek są widoczne dla każdego, kto podsłuchuje Twoją sieć lokalną.

## Raport urządzeń Home Assistanta

`tools/ha_raport.py` wypisuje obszary, urządzenia i identyfikatory encji, żeby na ich podstawie przygotować panel i automatyzacje. Tylko czyta dane, niczego nie wysyła i nie otwiera plików z hasłami. Uruchom w Homedroidzie, w terminalu **Alpine Linux**:

```sh
curl -fsSL https://raw.githubusercontent.com/Jack4B/homedroidConfigAppRedmi/claude/busy-rubin-755lxw/tools/ha_raport.py -o /root/ha_raport.py && /opt/homeassistant/bin/python /root/ha_raport.py
```

Raport zawiera nazwy urządzeń i identyfikatory encji, które mogą mieć w sobie numer seryjny. Nie publikuj go.

## Budowanie lokalne

Potrzebne są JDK 17 lub nowszy i Android SDK 36.

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

Baza producentów kart sieciowych (`res/raw/oui.txt`) to wyciąg z publicznego rejestru IEEE.
