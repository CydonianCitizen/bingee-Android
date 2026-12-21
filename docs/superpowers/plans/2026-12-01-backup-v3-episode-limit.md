# Piano di implementazione del limite episodi nel backup v3

> Esecuzione nella sessione corrente con test di regressione e controllo finale Ponytail.

**Obiettivo.** Riesportare e ripristinare in v3 gli episodi e i progressi ammessi dal restore v1/v2 quando il JSON risultante rientra in 50 MiB.

**Approccio.** Condividere il limite di 500.000 record per ciascuna lista di episodi e progressi fra encoder, parser e validatore del backup. Lasciare a TV Time il suo limite di 100.000 episodi. Aggiornare lo schema JSON v3 e la documentazione pubblica.

**Specifica.** Correzione approvata nella conversazione e rilievo 2 dell’audit del 30 novembre 2026.

## Vincoli

- Mantenere 50 MiB di UTF-8 effettivo, 50.000 titoli, 100.000 stagioni, Room 9 e il formato JSON v3.
- Accettare ancora v1 e v2. Le app con il vecchio lettore v3 rifiuteranno i nuovi v3 sopra 100.000 episodi o progressi.
- Conservare la semantica dei dati e la transazione di ripristino. Le modifiche locali preesistenti fanno parte della base di verifica.

## 1. Dimostrare e correggere il limite

- [x] In `BackupJsonCodecTest.kt`, usare una fixture v1/v2 con 100.001 episodi, appartenenza alla libreria e progressi datati. Verificare che export, parse e validazione v3 conservino il grafo. Eseguire il caso sul codice attuale e osservare `EXPORT_TOO_LARGE`.
- [x] In `BackupModels.kt`, `BackupJsonCodec.kt` e `BackupValidation.kt`, usare un unico limite di 500.000 per episodi e progressi di tutte le versioni. Conservare il limite di TV Time nel suo proprietario. Mantenere i test sul tetto dei byte e verificare il rifiuto a 500.001 record per lista.
- [x] Aggiornare lo schema v3 e le pagine canoniche che indicano i limiti.

## 2. Verificare l’intero percorso

- [x] In `BackupDataStoreTest.kt`, ripristinare in Room un piano v2 da 100.001 episodi, esportare v3, validarlo e ripristinarlo. Verificare tutti gli identificativi degli episodi, due progressi con date diverse e i byte entro 50 MiB.
- [x] Eseguire i test mirati, Spotless, suite JVM, lint, build debug e assemblaggio dei test Android. Eseguire il round trip Room su un emulatore con pacchetto isolato.
- [x] Controllare il diff, lo schema Room e la conservazione delle modifiche preesistenti. Registrare risultati e limiti.

## Esito

- Prima della correzione, il test JVM raggiunge l’encoder v3 e fallisce con `BackupExportFailure`. Dopo la correzione, il round trip JVM da v1 e v2 verifica 100.001 episodi e 100.001 timestamp per versione. Il caso sopra il tetto verifica il rifiuto di entrambe le liste a 500.001 record.
- Spotless, 565 test JVM, lint con zero errori e 54 warning, build debug e assemblaggio AndroidTest riusciti. I due schemi JSON v3 coincidono.
- Su Pixel 9a virtuale con API 37 e pacchetto isolato, 31 test Room, backup e migrazioni riusciti. La prova verifica tutti i 100.001 identificativi e due timestamp attraverso Room, export v3 e restore. Il runner Gradle ha restituito un errore di individuazione dell’APK di test. Dopo l’assemblaggio separato, ADB ha eseguito gli stessi casi.
- Il picco di memoria vicino a 50 MiB resta da misurare su Android. Il diff dello schema Room è vuoto. Le modifiche locali preesistenti sono preservate.
