# Piano di implementazione per proteggere le catture dell’editor TMDB

> Esecuzione nella sessione corrente con test di regressione e controllo finale Ponytail.

**Obiettivo.** Proteggere dalle catture il token inserito nell’editor condiviso da onboarding e Impostazioni. Rimascherarlo quando la schermata entra in pausa.

**Approccio.** In `CredentialEditor.kt`, usare la finestra dell’Activity corrente. Un effetto Compose applica `FLAG_SECURE` finché l’editor è presente e rimuove il flag in uscita solo se lo aveva aggiunto. `ON_PAUSE` reimposta la visibilità del token. La finestra resta protetta anche con il campo mascherato.

## 1. Provare e correggere

- [x] In `CredentialCaptureProtectionTest.kt`, montare l’editor in una vera Activity Android. Usare un colore di controllo per verificare le catture di sistema prima di entrare, con il token finto rivelato e dopo l’uscita.
- [x] Verificare che il token sia mascherato al rientro dopo la pausa e che un flag già impostato sulla finestra venga conservato.
- [x] Eseguire la prova sull’APK isolato prima del fix. La cattura di sistema include ancora la finestra con il token finto rivelato.
- [x] Applicare `FLAG_SECURE` e il rimascheramento nell’editor condiviso. Precisare il comportamento in `docs/privacy.md`.

## 2. Verificare

- [x] Ripetere la prova su Android con lo stesso token finto, incluse catture di sistema e transizioni Activity. Eseguire anche i test mirati di onboarding, credenziali e privacy.
- [x] Eseguire Spotless, suite JVM, lint, build debug e assemblaggio AndroidTest. Controllare il diff e registrare gli esiti.

## Esito

- Su Pixel 9a emulato, Android API 37, la cattura di sistema esclude la finestra mentre il token finto è rivelato. Il valore è mascherato al rientro e la cattura include di nuovo la finestra all’uscita. Il test copre anche il caso con il flag già impostato.
- Due prove mirate e 11 test Android nella suite di credenziali, privacy e avvio offline, tutti riusciti. I due test mirati sono stati ripetuti nella suite. Emulatore chiuso dopo le prove.
- 569 test JVM, zero errori e zero salti. Spotless, build debug e assemblaggio AndroidTest riusciti. Lint con zero errori e 54 warning.
- Log in `.audit/tmdb-editor-secure-capture-2026-12-01/`.
