# Memory and checkpoint resume

[Overview](../README.md) · [Device checks](../DIAGNOSTICS.md)

A session can forget an instruction while the connection stays open. It can also end and start a new history. Build 36 tests continuity across calls. The context marker helps investigate the first case independently.

## What goes over the wire

| Start path | History identity | State offered |
| --- | --- | --- |
| Default voice, memory off | No memory history requested | None |
| Default voice, memory on | New UUID and incremented history number | Complete eligible `state_snapshot` |
| Resume last history once | Previous UUID and number with `resume=true` | `state_checkpoint` containing the revision and last update ID |
| Fastest test | No memory history requested | None |

The one-shot startup probes use synthetic fields and stop before capture. They never load saved tasks.

The [peer](../kernel/service/src/inc/fun/joyride/skydive/SkydivePeer.kt) prepares the offer. [Signaling](../kernel/service/src/inc/fun/joyride/skydive/SkydiveSignaling.java) keeps the snapshot and checkpoint mutually exclusive. On a resumed call, the [session handler](../kernel/runtime/skydive/session.mjs) compares the returned ID, number, resume flag, retention, remaining item count, optional sequence and revision before activation. A mismatch stops startup. A match says which state the service acknowledged. Only a recall test tells us what the assistant can use.

## Local state

- [MemoryVault](../kernel/service/src/inc/fun/joyride/skydive/MemoryVault.kt) uses an Android Keystore key and AES-GCM to protect state in private no-backup storage. A fresh interactive login, sign-out or explicit erase invalidates the previous writer. An ordinary token refresh preserves state.
- [MemoryState](../kernel/service/src/inc/fun/joyride/skydive/MemoryState.kt) validates revisions, record references and expiry. A successful save receipt follows a durable write and read-back. A repeated identical update can receive the same receipt. Receipt counts therefore do not measure conversation turns or unique notes.
- [MemoryJournal](../kernel/service/src/inc/fun/joyride/skydive/MemoryJournal.kt) keeps small edits in a bounded encrypted file. A full checkpoint replaces it on the 128th edit, sooner if the journal would exceed 96 KiB, and before a new offer. Old versions of edited records may remain encrypted until compaction.
- Limits include 8 MiB of serialized local state, 32,768 items and 512 KiB per assembled update. A previous version reached its 512 KiB total state limit during a live call. The larger local budget still cannot guarantee that a full snapshot will fit a server request.

### Eligibility

A regular call on this build must first establish a history identity and commit a new update. Earlier builds retained state without that identity. Resume requires the latest save to be less than eight hours old. The client refuses to resume if the clock has moved behind the save time or if expired items would change the snapshot. Preparing an offer consumes eligibility until another new edit commits. A failed handshake leaves the saved task state available for a regular start.

The eight-hour gate is a local experiment informed by Mac client behavior. The Android request keeps a 14-day retention field. Neither tells us the model's context length or guarantees service retention.

## Paging experiment

Run `python3 scripts/archive_lab.py` from the repository root. The [lab](../scripts/archive_lab.py) freezes a synthetic history at an origin revision and orders items by descending creation time with ascending ID as a tie-breaker. A 96 KiB initial budget fits 366 records in this fixture. The other 7,134 records fit into eight pages and 59 chunks. The tests check reconstruction, repeated requests, cursor gaps, incorrect origins, duplicate IDs and unsupported inputs.

The 256 KiB page budget and 32 KiB chunks are experimental. The fixture's envelope is illustrative. The Android app does not send these pages. Before enabling live paging, verify stream negotiation, page numbering, end-of-archive behavior and file dependencies. Keep the offered archive immutable while new updates arrive. Never infer an item sequence from a revision or save count.
