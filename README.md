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
| Speedtest chiesto dalla pagina: latenza, jitter, download e upload con Cloudflare (4 connessioni, 8 s) | sì; in upload contano solo i blocchi confermati dal server, perché Android non dice quanti byte sono ancora nel buffer |

La sonda si presenta come **gestita da Android** (`system.managed_by`): riavvio, aggiornamenti, reti
Wi-Fi e watchdog non arrivano dal server, che lo spiega nella pagina della sonda.

Non ancora presenti: router ZTE e TP-Link, cambio dell'indirizzo del server dalla pagina. Il server sa che questa sonda non li ha e non li
chiede.

## Uso

1. Nella dashboard: *Impostazioni → Sonde → Aggiungi una sonda*, copia il token.
2. Nell'app: indirizzo dei report (`https://netmonhome.net/api/report` di default), token, nome
   della sonda → *Salva*.
3. Aggiungi i dispositivi (nome e IP), oppure lasciali vuoti se il server li ha già: arrivano con la
   prima risposta.
4. FRITZ!Box (facoltativo): accendi l'interruttore, scrivi indirizzo, utente e password, premi
   *Prova* e poi *Salva*. Nel FRITZ!Box serve un utente con *Impostazioni FRITZ!Box* e, in *Rete
   domestica → Rete → Impostazioni di rete*, *Consenti accesso per applicazioni*. Utente e password
   restano sul telefono: al server va solo il riepilogo.
5. Accendi l'interruttore *Sonda*. Resta una notifica fissa: la sonda gira con lo schermo spento.
6. Tocca *Escludi dall'ottimizzazione* e lascia il telefono in carica. Su alcuni telefoni (Xiaomi,
   Huawei, Samsung…) va anche permesso l'avvio automatico nelle impostazioni della batteria.

Dopo un riavvio del telefono la sonda riparte da sola, se era accesa.

## Compilare

Serve JDK 17+ e l'Android SDK (piattaforma 35).

```bash
./gradlew testDebugUnitTest assembleDebug
```

L'APK è in `app/build/outputs/apk/debug/app-debug.apk`. GitHub Actions lo compila a ogni push
(artefatto `netmon-sonda-debug`).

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
| `SystemInfo.kt` | stato del telefono per il campo `system` |
| `ProbeService.kt` | servizio in primo piano con notifica e wake lock |
| `BootReceiver.kt` | riaccensione dopo il riavvio del telefono |
| `MainActivity.kt` | schermata: stato, dispositivi, server |
