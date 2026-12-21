# Changelog

All notable changes to Bingee are documented in this file.

## [1.4.0-rc.1] — 2026-12-21 (Pre-release, versionCode 13)

> **IMPORTANTE — MIGRAZIONE OBBLIGATORIA DEI DATI**
>
> Questa pre-release reimposta lo schema locale Room alla nuova baseline **v1** e non esegue migrazioni automatiche in-place dai database legacy (v9/v12).
>
> Prima di installare `1.4.0-rc.1` su un dispositivo con una versione precedente:
> 1. **Esporta** tutti i tuoi dati dalla vecchia versione dell'app (Impostazioni → Backup / Esporta dati).
> 2. **Disinstalla** la vecchia versione dell'app.
> 3. **Esegui un'installazione pulita** di `1.4.0-rc.1`.
> 4. **Ripristina** il backup esportato nella nuova app.
>
> In caso di database legacy incompatibile, l'app mostra una schermata di protezione senza distruggere il file esistente.

### Highlights
- **Database baseline Room v1**: reset controllato dello schema Room alla baseline v1 con `DatabaseCompatibilityCheck` e schermata `IncompatibleDatabaseScreen` per la protezione dei database legacy.
- **Backup portabile v4**: nuovo contratto JSON minimale non compresso (`bingee-backup`, `schemaVersion: 4`) con codec, writer, validazione rigorosa e restore transazionale (documentazione e schema in `docs/backup-format-v4.md` e `docs/backup/bingee-backup-v4.schema.json`).
- **Hardening dati e sicurezza**: protezioni su credenziali TMDB (`CredentialCaptureProtectionTest`, `AndroidKeystoreTmdbCredentialCipherTest`), rate-limit tracking TMDB, coalescenza richieste in-flight e worker `MetadataBackfillWorker`.
- **CI e benchmark**: separazione netta tra test funzionali (`android-ci.yml`) e benchmark di scala/E2E (`benchmarks.yml`, `workflow_dispatch`), con pinning SHA delle GitHub Actions e copertura dei nuovi test strumentali su API 33.

### Verifica
- Suite strumentale completa ARM64 / API 33: **520/520** test passati.
- Build Release: `:app:assembleRelease` verificata con successo.
