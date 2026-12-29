---
name: release-check
description: Verify release readiness for Android, desktop or web changes, including real package behavior, upgrades, recovery and hardware gaps. Use for release checks or preflight reviews.
---

Read the current repository's release docs and scripts first. Scope the checks to the affected product. A readiness request alone grants no authority to sign with production keys, publish, send messages or deploy.

- Identify revision and artifact. Test the actual packaged output in isolation where possible. Keep source tests, install tests and live checks distinct. Use disposable accounts and data.
- Android: check clean install and upgrade with compatible test signatures, retained state, permission denial and revocation, and process restart. Exercise representative supported API levels. Record emulator versus physical device and any accessory actually used.
- Linux desktop: use an isolated user profile and display. Exercise the relevant backend, launch from the installed package, open/edit/save/reopen a disposable document, then check cleanup and rollback where relevant. Distinguish nested compositors from physical sessions.
- Web: test a narrow viewport, slow or unavailable dependencies, keyboard interaction, refresh and retry where relevant. Check both visible recovery and persisted side effects. Use local mail or push sinks.
- Track failed attempts even when reruns pass. Investigate the first failure, repeat the smallest repro and state whether the cause is known. Distinguish skipped, blocked, failed, flaky and passed.
- End with a readiness decision for the tested scope. Name blockers, evidence and the shortest remaining real-device or access-dependent check. Avoid asking for credentials in chat.
