# Piano di implementazione per la concorrenza dello store TMDB

> Esecuzione nella sessione corrente con test di regressione e controllo finale Ponytail.

**Obiettivo.** Una richiesta TMDB che legge la credenziale durante una sostituzione deve aspettare che il salvataggio termini e poi leggere il nuovo valore.

**Approccio.** Un solo `Mutex` in `EncryptedTmdbCredentialStore.kt`, già singleton nel binding Hilt. Lettura, scrittura e cancellazione condividono la stessa sezione critica su `Dispatchers.IO`, inclusi cifratura, decifratura e ciclo di vita della chiave. Il repository gestisce l’ordine fra validazione e stato della credenziale. Le chiamate HTTP si svolgono fuori dalla sezione critica dello store.

## 1. Dimostrare e correggere la lettura concorrente

- [x] In `EncryptedTmdbCredentialStoreTest.kt`, inizializzare il file finto con la prima credenziale e usare due segnali per bloccare e rilasciare la sostituzione. Avviare una lettura durante la scrittura. Verificare che attenda, poi restituisca la seconda credenziale.
- [x] Eseguire il caso singolo sullo store attuale. Il test fallisce perché la lettura termina mentre la sostituzione è ancora aperta.
- [x] In `EncryptedTmdbCredentialStore.kt`, applicare il mutex comune a `read()`, `save()` e `delete()`. Il caso concorrente passa. Il difetto è verificato con file e cifratura finti. Il confine condiviso propaga la cancellazione e conserva il mapping `CorruptedData` e la gestione del file assente.

## 2. Verificare

- [x] Eseguire Spotless, suite JVM, lint, build debug e assemblaggio AndroidTest.
- [x] Su emulatore con pacchetto isolato, eseguire i test di credenziali e privacy e la prova di avvio offline.
- [x] Controllare il diff e registrare gli esiti e il perimetro delle prove.

## Esito

- Prima del fix, la lettura restituisce un risultato mentre il file finto è ancora in scrittura. Dopo il fix, attende il rilascio e legge la seconda credenziale.
- 569 test JVM, zero errori e zero salti. Spotless, build debug e assemblaggio AndroidTest riusciti. Lint con zero errori e 54 warning.
- Nove test Android di credenziali, privacy e avvio offline passati su Pixel 9a emulato, API 37 e pacchetto isolato, in modalità aereo con Wi-Fi e dati disattivati. La prova di concorrenza è JVM con file e cifratura finti. Emulatore chiuso dopo le prove.
- Log in `.audit/tmdb-credential-store-2026-12-01/`.
