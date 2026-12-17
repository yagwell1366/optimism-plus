# Conversations and long-term memory

## Local workspace

The workspace lives in app-private storage excluded from Android backups (`noBackupFilesDir/assistant/`). Clearing app storage or uninstalling removes the workspace. Chat and voice share the same SQLite stores. The production app needs no companion backend. See [provider data flows](operations.md) for the network requests it makes.

The [Rust assistant core](../android/assistant-core/) compiles into `libassistant_core.so` (`arm64-v8a` and `x86_64`) and is invoked from Kotlin through the panic-safe JNI boundary in [NativeAssistantBridge.kt](../android/app/src/main/java/com/ayaf/personalassistant/memory/NativeAssistantBridge.kt) and [DeviceAssistant.kt](../android/app/src/main/java/com/ayaf/personalassistant/memory/DeviceAssistant.kt). SQLite is statically linked via `rusqlite` with WAL mode, `busy_timeout`, `foreign_keys`, and `secure_delete` on `memories.db`. The [preparation script](../android/prepare_memory.py) downloads and quantizes [Potion Base 4M](https://huggingface.co/minishlab/potion-base-4M) into compact int8 weights (~4.1 MB) bundled in app assets.

| Store | What it holds | Rust Module |
| --- | --- | --- |
| Memory database (`memories.db`) | Durable facts across 10 sections, keyword postings, per-model embedding vectors, and ID/date audit trail | [memory/mod.rs](../android/assistant-core/src/memory/mod.rs) |
| Session database (`sessions.db`) | Chat sessions, messages, expiring notes, and the living user profile | [storage/sessions.rs](../android/assistant-core/src/storage/sessions.rs) |
| Goals database (`goals.db`) | Goals, tasks, dependencies, schedules, and task events | [storage/goals.rs](../android/assistant-core/src/storage/goals.rs) |
| Skills database (`skills.db`) | Approved reusable skills and pending AI skill proposals | [storage/skills.rs](../android/assistant-core/src/storage/skills.rs) |
| Scheduler database (`scheduler.db`) | Task claims, per-goal delays, outreach cooldown, heartbeat schedule, legacy wake timer, and paused goals | [storage/scheduler.rs](../android/assistant-core/src/storage/scheduler.rs) |

## Retrieval, embedders, and writes

- **Keyword search** indexes NFKD-folded normalized words, tags, and section names in the same SQLite transaction as the fact. It works offline with zero embedding model overhead.
- **Selectable embedders** in **AI Settings → Memory**
  - **Off (Keyword only)**: No embedding model runs; the `recall` tool is hidden while automatic context retrieval and `browse` remain available.
  - **On device (Potion 4M)**: Bundled quantized 128-dimensional English embedder running natively in Rust with unrolled SIMD-friendly cosine similarity.
  - **OpenRouter / OpenAI compatible**: Sends batched `/embeddings` requests using the user's chosen embedding model (and optional custom endpoint/key, inheriting the saved provider key by default).
  - Each stored vector records its `vector_model` identifier. Switching embedders re-indexes existing facts in batches of up to 32. If an API embedder is unreachable, retrieval falls back cleanly to keyword search.
- **Semantic deduplication & access tracking**: Saving a fact checks exact normalized duplicates in the same section and (when an embedder is active) updates same-section near-duplicates with cosine similarity ≥ 0.85. Automatic context retrieval and `recall` update `last_accessed` and `access_count` metadata.
- **Living user profile**: When enabled, memory additions, edits, and deletions asynchronously refresh a synthesized user profile in `sessions.db` using your active model (guarded against stale writes). If disabled or not yet generated, the assistant falls back to a bounded summary of recent core facts.
- **Conversation compaction**: Long sessions compact older turns into a running summary using your selected model to keep prompt size bounded.

## Scheduling and recovery

Android persists a JobScheduler job. Configure the model and quiet hours in **AI Settings → Memory**.

The Rust goal store accepts up to 64 steps per new plan. Each step can depend on earlier steps by number. The store resolves those numbers to task IDs in one SQLite transaction. Confirmed and explicitly skipped prerequisites release dependent tasks. A failed prerequisite keeps its branch blocked.

The scheduler ranks only eligible work. It considers explicit times, deadlines within a day, priority, deadline order and the number of steps a task unlocks. Each claim reserves a task revision for five minutes. A check-in is revalidated against the current goal, dependency state and task revision before dispatch. Notification actions carry the revision, so an old action cannot complete a later occurrence. The database records dispatch before asking Android to present the message. This does not establish that the person saw it.

Timed reminders use the stored title and can run offline. Flexible coaching uses the configured provider. A 150-minute heartbeat can review an active goal without steps. Scheduled reviews have read-only model tools. A new user message can initiate edits. The app spaces routine outreach by at least ten minutes, doubles the follow-up interval after each unanswered check, and stops after the task's retry budget. A user can restart check-ins by rescheduling the task. Provider failures use a separate delay capped at two hours.

Quiet hours run from 11 pm to 7 am local time when enabled. Explicit triggers stay eligible during quiet hours and require check-ins to be enabled for the goal and app. Android may delay the job, particularly in Doze. Repeating tasks use fixed intervals in seconds and advance on confirmation. Missed intervals are skipped, and snoozing preserves the original recurring trigger. Fixed intervals can shift local clock time across daylight-saving changes.

## Cleanup

**Daily memory cleanup** is opt-in with proactive check-ins (and can also be triggered manually with **Run cleanup now**). It compresses previous daily logs, episodes older than 7 days, and health entries older than 30 days using the proactive model, and flags memories unaccessed for 30+ days as stale. Failed summarizations and entries edited during a run are preserved via compare-and-swap deletion (`delete_if_current`).
