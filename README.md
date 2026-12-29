# NetMon Sonda per Android

App Android che fa da **sonda** per [NetMon Light](https://github.com/ba1090/NetMonLight): un telefono
(o un tablet) lasciato in casa al posto del Raspberry Pi. Fa ping ai dispositivi della rete di casa e
manda i risultati al server con lo stesso protocollo della sonda Python (`probe/probe.py`): il server
non va cambiato.

## Cosa fa

| Funzione | Come nella sonda Python |
|---|---|
| Ping dei dispositivi ogni `interval` secondi, ordine che ruota, al massimo `ping_parallel` insieme | sì (con il comando `ping` di Android: un'app non può aprire socket ICMP raw) |
| Report a `/api/report` con token, `X-Netmon-Instance` e `X-Netmon-Host` | sì |
| Configurazione scambiata con il server (vince `config_rev` più alto), controllata campo per campo | sì (`clean_remote`) |
| Controllo della configurazione tra due cicli (`/api/probe-config`, `config_poll`) | sì |
| Misure messe da parte se il server non risponde, inviate dopo a `/api/backfill` (max 5000, a blocchi di 200) | sì |
| Token usato da un altro dispositivo (409): dati trattenuti, messaggio nell'app | sì |
| Sonda spostata dal server (410 `moved`) | sì |
| Stato del telefono in `system`: modello, Android, memoria, spazio, batteria, rete, segnale Wi-Fi | sì, con le stesse chiavi |
| FRITZ!Box principale: Internet, IP pubblico, velocità, reti Wi-Fi e client, ospiti, mappa mesh, dispositivi in rete, fibra | sì (TR-064 riscritto in Kotlin al posto di `fritzconnection`) |
| Traffico Internet del FRITZ!Box ogni `traffic_interval` secondi, anche nel buffer | sì |
| Altri FRITZ!Box (fino a `fritz_max`, scelto dall'amministratore): ripetitori «solo Wi-Fi» o FRITZ!Box principali di un altro posto, con il loro traffico (`router_poll`) | sì |
| Controllo di sicurezza di un dispositivo chiesto dalla pagina (veloce, standard, approfondito): porte aperte e domande innocue ai servizi (password, certificato), solo indirizzi della rete di casa | sì |
| Porte già viste aperte provate quando il ping fallisce (`port_check`): il dispositivo resta acceso | sì |
| Router 4G/5G ZTE (MC7010, MC801A, MF289…): segnale 4G/5G, operatore, velocità, consumo del mese e soglia del piano, traffico nello storico (id `zte`) | sì (accesso SHA256, `LOGIN_MULTI_USER` o base64; pausa crescente se il router non risponde; nessun nuovo accesso per 5 minuti se qualcuno è nella pagina del router) |
| Router 4G/5G TP-Link (Archer NX200-Outdoor e simili, pagina cifrata «GDPR»): gli stessi dati, traffico con id `tplink` | sì (firma RSA e AES-128-CBC; entra, legge ed esce; aspetta 5 minuti se qualcuno è nella pagina del router) |
| Speedtest chiesto dalla pagina: latenza, jitter, download e upload con Cloudflare (4 connessioni, 8 s) | sì; in upload contano solo i blocchi confermati dal server, perché Android non dice quanti byte sono ancora nel buffer |

La sonda si presenta come **gestita da Android** (`system.managed_by`): riavvio, aggiornamenti, reti
Wi-Fi e watchdog non arrivano dal server, che lo spiega nella pagina della sonda.

Il nuovo indirizzo del server si può chiedere anche dalla pagina della sonda (*Impostazioni → Sonde*): l'app lo
prova con il suo token e ci passa solo se quel server la riconosce. Serve un server NetMon Light che accetti il
cambio per le sonde gestite (`system.server_change_managed`).

## Uso

1. Nella dashboard: *Impostazioni → Sonde → Aggiungi una sonda*, copia il token.
2. Nell'app: indirizzo dei report (`https://netmonhome.net/api/report` di default), token (con l'occhio
   lo vedi mentre lo scrivi), nome
   della sonda → *Salva*.
3. Aggiungi i dispositivi (nome e IP), oppure lasciali vuoti se il server li ha già: arrivano con la
   prima risposta.
4. FRITZ!Box (facoltativo): accendi l'interruttore, scrivi indirizzo, utente e password, premi
   *Prova* e poi *Salva*. Nel FRITZ!Box serve un utente con *Impostazioni FRITZ!Box* e, in *Rete
   domestica → Rete → Impostazioni di rete*, *Consenti accesso per applicazioni*. Utente e password
   restano sul telefono: al server va solo il riepilogo.
5. Router 4G/5G ZTE o TP-Link (facoltativo): accendi l'interruttore, scrivi indirizzo e password della
   pagina web del router (l'utente di solito non serve), premi *Prova* e poi *Salva*. Si legge soltanto:
   nessuna impostazione del router viene cambiata.
6. Accendi l'interruttore *Sonda*. Resta una notifica fissa: la sonda gira con lo schermo spento.
7. Tocca *Escludi dall'ottimizzazione* e lascia il telefono in carica. A batteria e con lo schermo
   spento Android mette il telefono in Doze e la sonda non misura per qualche minuto alla volta; alla
   corrente non succede. Se deve restare a batteria, nelle impostazioni dell'app scegli batteria «Senza
   restrizioni» e spegni i risparmi energetici del produttore (OnePlus, Oppo, Samsung, Xiaomi, Huawei…):
   la GUIDA del server (C5) li elenca, e https://dontkillmyapp.com li spiega per marca. Il *Registro*
   segnala le pause con «App ferma per …: telefono in sospensione».

Dopo un riavvio del telefono la sonda riparte da sola, se era accesa.

## Compilare

Serve JDK 17+ e l'Android SDK (piattaforma 35).

```bash
./gradlew testDebugUnitTest assembleDebug
```

L'APK è in `app/build/outputs/apk/debug/app-debug.apk`. A ogni push su `main` GitHub Actions lo
compila e lo pubblica nella release della versione (`v` più il contenuto di `VERSION`), che diventa
l'ultima. Questo link porta sempre all'ultima versione, da aprire sul telefono:
https://github.com/ba1090/NetMon-apk/releases/latest/download/netmon-sonda.apk

È lo stesso link dell'email d'invito e della guida del server. Nella pagina della release lo stesso
APK c'è anche con la versione nel nome, per esempio `netmon-sonda-1.2.20261229.100416.apk`:
https://github.com/ba1090/NetMon-apk/releases/latest

Le pull request pubblicano invece una
build di prova nella pre-release `debug`:
https://github.com/ba1090/NetMon-apk/releases/download/debug/netmon-sonda-debug.apk

Per una release firmata crea `keystore.properties` nella cartella principale (non va nel repository):

```properties
storeFile=netmon.jks
storePassword=...
keyAlias=netmon
keyPassword=...
```

poi `./gradlew assembleRelease`.

## Struttura

| File | Cosa fa |
|---|---|
| `ProbeEngine.kt` | ciclo della sonda: ping, report, risposta del server, buffer, controllo configurazione |
| `ProbeConfig.kt` | configurazione, regole di validità (nomi, host, indirizzo del server), configurazione remota |
| `Pinger.kt` | ping con il comando di sistema, in parallelo e a rotazione |
| `ServerClient.kt` | richieste HTTP al server, errori 409/410 |
| `ReportBuffer.kt` | misure in attesa (`buffer.jsonl`) |
| `Tr064.kt` | client TR-064 del FRITZ!Box: servizi, azioni SOAP, autenticazione Digest |
| `Speedtest.kt` | speedtest con Cloudflare (come `run_speedtest` di `probe.py`) |
| `Scanner.kt` | controllo di sicurezza e controllo delle porte (come `run_scan` e `port_check` di `probe.py`) |
| `Fritz.kt` | riepilogo del FRITZ!Box (come la classe `Fritz` di `probe.py`) e campionatore del traffico |
| `MobileRouter.kt` | router 4G/5G: sessioni, riepilogo per il report, prova dall'app (come `mobile_router` e `mobile_summary` di `probe.py`) |
| `Zte.kt` | router ZTE con la pagina «goform» (come `ZteRouter` di `sysops.py`) |
| `Tplink.kt` | router TP-Link con la pagina cifrata (come `TplinkRouter` di `sysops.py`) |
| `SystemInfo.kt` | stato del telefono per il campo `system` |
| `ProbeService.kt` | servizio in primo piano con notifica e wake lock |
| `BootReceiver.kt` | riaccensione dopo il riavvio del telefono |
| `MainActivity.kt` | schermata con menu laterale, una sezione alla volta: Stato, Server, Router, Dispositivi |
| `Theme.kt` | tema «Oceano», logo, icone e riquadri come la pagina della sonda (`config_web.py`) |

## Versione

L'app ha la stessa versione del server NetMonLight: è nel file `VERSION` (es. `1.2.20261229.100416`) e la sonda
la manda al server in `system.version`. Quando esce una versione nuova del server, copia il suo `VERSION` qui.
Il `versionCode` per Android viene da data e ora della versione, così ogni versione nuova si installa come aggiornamento.

## Sicurezza

- Token della sonda e password dei router stanno in `config.json`, nei file privati dell'app. Le altre app non
  li leggono; backup e passaggio a un telefono nuovo li escludono (`allowBackup`, `data_extraction_rules.xml`). Su
  un telefono nuovo si riscrivono.
- L'APK pubblicato non è «debuggable»: via USB quei file non si leggono direttamente con `adb shell run-as`.
- Limite noto: l'APK è firmato con `app/debug.keystore`, che è pubblica in questo repository. Chiunque può
  firmare un APK che Android accetta come aggiornamento di questa app: installa solo quello delle release.
- Il token parte in chiaro (`http://`) solo verso la rete di casa: lo controllano `validServerUrl` quando si salva
  l'indirizzo e `ServerClient` a ogni richiesta. `netmonhome.net`, GitHub e Cloudflare sono solo `https://`.

## Aggiornamento automatico

Acceso di serie (Stato › Aggiornamenti). Una volta al giorno il servizio della sonda legge l'ultima release
di GitHub (`releases/latest`, la stessa del link fisso). Se è più nuova scarica `netmon-sonda.apk` e
controlla dimensione, impronta SHA-256 data da GitHub, nome del pacchetto, versione e chiave di firma. Poi
lo installa con `PackageInstaller`. Il pulsante «Controlla ora» fa lo stesso subito.

- Da Android 12 l'installazione è silenziosa (`USER_ACTION_NOT_REQUIRED`: l'app aggiorna se stessa).
- Fino ad Android 11, o se il telefono chiede comunque conferma, arriva una notifica: un tocco e Android installa.
- Serve il permesso «Installa app sconosciute» per NetMon: il riquadro Aggiornamenti ha il pulsante per darlo.
- Dopo l'aggiornamento Android riavvia l'app e `BootReceiver` riaccende la sonda (`MY_PACKAGE_REPLACED`).
- Esiti e errori finiscono nel Registro. Un'installazione non riuscita si riprova dopo 6 ore.

Un'app di una versione precedente all'aggiornamento automatico va aggiornata a mano una volta, dal link fisso.
