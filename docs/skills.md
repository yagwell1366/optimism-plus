# Skills and proposals

Under **Skills**, create a reusable instruction such as “When I ask for a project recap, list one blocker and the next action.” Review proposed changes under **Proposals**. Avoid embedding secrets in instructions because a model may receive their contents.

Skills are stored locally in `skills.db` inside the app's private workspace (`noBackupFilesDir/assistant/skills.db`), separate from long-term memory (`memories.db`) and chat sessions (`sessions.db`).

## Local operations

These route names describe in-process calls from the Android UI to the Rust core (`DeviceAssistant` → `NativeAssistantBridge` → `router.rs` → `storage/skills.rs`).

- `GET /skills` lists active and disabled skills without full instructions
- `POST /skills` creates an active skill
- `GET /skills/{id}` reads a full skill
- `PUT /skills/{id}` edits a skill or changes `enabled`
- `DELETE /skills/{id}` removes a skill
- `GET /skill-proposals?status=pending` lists review items
- `GET /skill-proposals/{id}` reads a proposal
- `PUT /skill-proposals/{id}` edits a pending proposal before approval
- `POST /skill-proposals/{id}/approve` activates a new skill or applies an edit
- `POST /skill-proposals/{id}/reject` rejects a pending proposal

Edit proposals carry `base_updated_at`. Approval fails with conflict (409) if the target skill changed since the proposal was made. Editing a stale proposal in the Android review dialog rebases it onto the current skill before approval.

## Runtime behavior

In assistant mode, the model sees a compact index of enabled skills. It can request full instructions with `read_skill`. The `propose_new_skill` and `propose_skill_edit` tools create pending items. You decide whether to approve them. Scheduled reviews have read-only tools. The chat bubble mode limits the tool list to memory, notes and time. See the [tool selection rules](../android/assistant-core/src/agent/tools.rs).
