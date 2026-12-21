# Piano di implementazione per l’integrità della CI Android

> Esecuzione nella sessione corrente con verifica dei riferimenti ufficiali e controllo finale Ponytail.

**Obiettivo.** Fissare il codice delle GitHub Actions e il checksum della distribuzione Gradle usata dal wrapper.

**Approccio.** In `.github/workflows/android-ci.yml`, sostituire i 16 riferimenti `uses:` con gli SHA completi dei commit dietro i tag attuali delle sei Action upstream. Annotare i tag come commenti. In `gradle/wrapper/gradle-wrapper.properties`, aggiungere il digest ufficiale dello ZIP binario Gradle 9.6.1.

## 1. Applicare i vincoli di integrità

- [x] Risolvere e verificare gli SHA nei repository ufficiali, seguendo gli eventuali tag annotati fino al commit. Controllare che ogni percorso Action esista nello SHA scelto.
- [x] Fissare tutti i riferimenti `uses:` e aggiungere `distributionSha256Sum` dal catalogo ufficiale Gradle 9.6.1.
- [x] Verificare sintassi del workflow con `actionlint` 1.7.12. Controllare SHA, percorsi e diff.

## 2. Verificare il wrapper e i tre job

- [x] Usare un `GRADLE_USER_HOME` temporaneo e vuoto per far scaricare e verificare Gradle 9.6.1. Il wrapper avvia la versione attesa e crea il marcatore `.zip.ok`.
- [x] Eseguire la verifica locale dei tre job. Su Windows passa il comando di `build` con schema Room pulito e 569 test JVM. Su Android API 33 Google APIs x86_64, ADB esegue gli stessi filtri CI. Passano 164 test dati e 9 test UI, questi ultimi con rete disattivata.
- [x] Seguire il [workflow ospitato](https://github.com/CydonianCitizen/bingee/actions/runs/46629243287) fino all’esito dei tre job. Dopo l’autorizzazione, è stato pubblicato il commit `16a26ba` in un checkout isolato. La [PR draft #2](https://github.com/CydonianCitizen/bingee/pull/2) contiene i soli due file di configurazione. Il piano resta nella copia di lavoro locale.

## Esito

- I commit usati dalle sei Action corrispondono anche al [run riuscito di main](https://github.com/CydonianCitizen/bingee/actions/runs/46416273607). Il wrapper scarica lo ZIP Gradle 9.6.1 con il checksum ufficiale e la cache inizialmente vuota. Il JAR corrisponde al digest pubblicato da Gradle.
- In GitHub Actions, `build` e `data-instrumented` passano al primo tentativo. `ui-instrumented` si ferma prima dei test durante la risoluzione di Foojay 1.0.0. Il [rilancio UI](https://github.com/CydonianCitizen/bingee/actions/runs/46629243287/job/142584895457) passa sullo stesso commit. Il risultato finale del workflow è `success`.
- In locale, Foojay si risolve anche con cache delle dipendenze vuota. L’AVD API 33 è stato chiuso dopo i 164 test dati e i 9 test UI. Il gate build locale passa con 569 test JVM e lint con zero errori e 54 warning.
- Evidenze in `.audit/ci-integrity-2026-12-01/`.
