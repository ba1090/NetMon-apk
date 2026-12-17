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

La sonda si presenta come **gestita da Android** (`system.managed_by`): riavvio, aggiornamenti, reti
Wi-Fi e watchdog non arrivano dal server, che lo spiega nella pagina della sonda.

Non ancora presenti: FRITZ!Box, router ZTE e TP-Link, speedtest, controllo di sicurezza dei dispositivi
(porte), cambio dell'indirizzo del server dalla pagina. Il server sa che questa sonda non li ha e non li
chiede.

## Uso

1. Nella dashboard: *Impostazioni → Sonde → Aggiungi una sonda*, copia il token.
2. Nell'app: indirizzo dei report (`https://netmonhome.net/api/report` di default), token, nome
   della sonda → *Salva*.
3. Aggiungi i dispositivi (nome e IP), oppure lasciali vuoti se il server li ha già: arrivano con la
   prima risposta.
4. Accendi l'interruttore *Sonda*. Resta una notifica fissa: la sonda gira con lo schermo spento.
5. Tocca *Escludi dall'ottimizzazione* e lascia il telefono in carica. Su alcuni telefoni (Xiaomi,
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
| `SystemInfo.kt` | stato del telefono per il campo `system` |
| `ProbeService.kt` | servizio in primo piano con notifica e wake lock |
| `BootReceiver.kt` | riaccensione dopo il riavvio del telefono |
| `MainActivity.kt` | schermata: stato, dispositivi, server |
