# Piano di implementazione del parser streaming per il backup

> Esecuzione nella sessione corrente con test di regressione e controllo finale Ponytail.

**Obiettivo.** Importare il backup v3 da 49,33 MiB con l’heap Android standard da 192 MiB, leggendo un record alla volta.

**Approccio.** In `BackupJsonCodec.kt`, passare da un buffer dell’intero file e un albero JSON completo a `JsonReader` su uno stream UTF-8 limitato. Riutilizzare i mapper esistenti su un singolo record. Verificare intestazione, versione e campi obbligatori anche con proprietà riordinate. Il documento tipizzato passa al validatore e alla transazione Room esistenti.

**Criterio Android.** Stesso file di 51.724.003 byte, SHA-256 `8662f6d88d18f565f4e6c44dddb7494755f146e390aaaa287e668b21d7c16260`. Pixel 9a virtuale, API 37, build debug con heap effettivo di 192 MiB. Verificare in Room 100.001 episodi e 100.001 progressi. Confrontare i massimi campionati Java e PSS con i dati precedenti e indicare la fase di ciascun picco.

## 1. Regressioni JVM

- [x] In `BackupJsonCodecTest.kt`, aggiungere il caso in cui `data` precede l’intestazione, con campo sconosciuto e ordine interno diverso. Verificare la parità del documento v3 e i default v1/v2.
- [x] Aggiungere prove sui due ingressi del codec per il limite di byte e il contenuto dopo la radice. Verificare che lo stream legga al massimo un byte oltre il limite e rimanga aperto. Il vecchio parser fallisce il test perché consuma anche i byte successivi.
- [x] Conservare i test sull’UTF-8, sui limiti delle raccolte, sui tipi esatti e sugli errori di versione.

## 2. Lettura di produzione

- [x] Applicare il limite di byte durante la lettura e decodificare UTF-8 con segnalazione degli errori. Conservare il contratto di proprietà dello stream.
- [x] Leggere radice e raccolte con `JsonReader`. Materializzare al massimo un record JSON alla volta e scartare i campi sconosciuti a livello di radice e raccolte. Rimandare i controlli dipendenti dalla versione fino alla lettura dell’intestazione completa.
- [x] Applicare i limiti prima di convertire il record oltre soglia. Preservare precedenza del limite di raccolta sugli errori nei suoi record, chiavi rimescolate, limiti 50 MiB e v1/v2/v3.
- [x] Eseguire i test mirati, Spotless, suite JVM, lint, build debug e assemblaggio AndroidTest.

## 3. Prova Android e confronto

- [x] Verificare l’hash della fixture originale sul PC e nell’emulatore. Usare APK isolati e la stessa sonda, con processi nuovi e database Room vuoti.
- [x] Ripetere l’import con heap standard da 192 MiB. Verificare conteggi, heap Java e PSS per fase. Conservare log, CSV e confronto sotto `.audit/`.
- [x] Eseguire i test Android mirati a backup e Room, controllare il diff e chiudere l’emulatore di prova.

## Risultati

- 568 test JVM riusciti. Spotless, build debug, assemblaggio AndroidTest e lint passati. Lint registra 54 warning e zero errori.
- Con heap da 192 MiB il restore verifica 100.001 episodi e 100.001 progressi. Picchi campionati di 63,47 MiB Java in lettura e parsing, 81,06 MiB Java nell’intero import e 204,86 MiB PSS. Il parser precedente raggiungeva 191,99 MiB Java e falliva prima della validazione.
- 31 test Room, backup e migrazioni riusciti. Il primo giro ViewModel registra un timeout sul retry di salvataggio/condivisione. Tutti e 6 i casi ViewModel passano ripetendo il gruppo su un processo nuovo.
- Tracce e confronto in `.audit/backup-streaming-2026-12-01/REPORT.md`.
