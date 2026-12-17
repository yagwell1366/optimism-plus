use std::sync::OnceLock;

use serde_json::{json, Value};

pub const CHAT_MODE_TOOLS: &[&str] = &[
    "recall",
    "browse",
    "remember",
    "revise",
    "delete",
    "add_note",
    "update_note",
    "remove_note",
    "list_notes",
    "get_current_time",
];

pub const CHAT_MODE_EXCLUDED_SECTIONS: &[&str] = &[
    "agentic_instructions",
    "autonomous_instructions",
    "skill_instructions",
    "available_skills",
    "active_goals",
    "schedule_routines",
];

const SECTIONS_ENUM: &[&str] = &[
    "who",
    "people",
    "schedule_routines",
    "goals_plans",
    "preferences",
    "projects",
    "episodes",
    "health",
    "insights",
    "daily_log",
];

pub fn all_tools() -> &'static [Value] {
    static TOOLS: OnceLock<Vec<Value>> = OnceLock::new();
    TOOLS.get_or_init(|| {
        vec![
            json!({
                "type": "function",
                "function": {
                    "name": "delete",
                    "description": "Delete a memory permanently. Find it with memory context or browse first, then use the 'id' field (full UUID) — never the hash.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "memory_id": {
                                "type": "string",
                                "description": "Full UUID from a memory context or browse result"
                            }
                        },
                        "required": ["memory_id"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "get_current_time",
                    "description": "Get the current date and time in ISO 8601 format.",
                    "parameters": { "type": "object", "properties": {} }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "add_note",
                    "description": "Save a short-term note (max 10). Use for follow-ups, reminders, or temporary context. Clean up when no longer needed.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "content": { "type": "string", "description": "Concise, actionable note" },
                            "expires_in": {
                                "type": "string",
                                "description": "Auto-expire: '2 hours', '1 day', '1 week'. Omit for no expiry."
                            },
                            "tags": {
                                "type": "array",
                                "items": { "type": "string" },
                                "description": "Optional labels"
                            }
                        },
                        "required": ["content"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "update_note",
                    "description": "Update a note's content or expiry.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "note_id": { "type": "string", "description": "Note ID" },
                            "content": { "type": "string", "description": "New content" },
                            "expires_in": {
                                "type": "string",
                                "description": "New expiry. Omit to keep current."
                            }
                        },
                        "required": ["note_id"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "remove_note",
                    "description": "Remove a note.",
                    "parameters": {
                        "type": "object",
                        "properties": { "note_id": { "type": "string", "description": "Note ID" } },
                        "required": ["note_id"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "list_notes",
                    "description": "List all active notes.",
                    "parameters": { "type": "object", "properties": {} }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "recall",
                    "description": "Semantic search across memories. Rarely needed — prefer browse. Rephrase the user's words into a 1-5 word search term.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "query": {
                                "type": "string",
                                "description": "1-5 word search term, NOT the user's full sentence"
                            },
                            "section": {
                                "type": "string",
                                "enum": SECTIONS_ENUM,
                                "description": "Optional section filter"
                            },
                            "tags": {
                                "type": "array",
                                "items": { "type": "string" },
                                "description": "Optional tag filter"
                            }
                        },
                        "required": ["query"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "browse",
                    "description": "List all memories in a section, sorted by most recent. Primary memory access tool — use when the user asks about their life, schedule, plans, etc.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "section": {
                                "type": "string",
                                "enum": SECTIONS_ENUM,
                                "description": "Section to list"
                            }
                        },
                        "required": ["section"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "remember",
                    "description": "Store a durable fact for future conversations. Never store passwords/secrets or casual chat.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "content": { "type": "string", "description": "Concise statement of the fact" },
                            "section": {
                                "type": "string",
                                "enum": SECTIONS_ENUM,
                                "description": "who (identity/situation), people (relationships), schedule_routines (work/gym/sleep), goals_plans (savings/trips/deadlines), preferences (how they like things), projects (what they're building), episodes (events), health (sleep/mood/symptoms), insights (patterns), daily_log (follow-ups for today)"
                            },
                            "tags": {
                                "type": "array",
                                "items": { "type": "string" },
                                "description": "Optional labels"
                            },
                            "source": {
                                "type": "string",
                                "enum": ["explicit", "inferred"],
                                "description": "'explicit' (user said it) or 'inferred' (you deduced it)"
                            }
                        },
                        "required": ["content", "section"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "revise",
                    "description": "Update an existing memory when the user shares new info that changes the facts. Find it with memory context or browse first, use the 'id' (full UUID). Don't use it just to rephrase wording.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "memory_id": {
                                "type": "string",
                                "description": "Full UUID from a memory context or browse result"
                            },
                            "new_content": { "type": "string", "description": "Updated content" }
                        },
                        "required": ["memory_id", "new_content"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "create_goal",
                    "description": "Create a goal with its whole plan in one atomic call. Returns goal_id and task_ids in step order.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "tasks": {
                                "type":"array", "maxItems":64,
                                "description":"One step for simple reminders. Use after to reference earlier steps by number, starting at 1.",
                                "items":{"type":"object","required":["title"],"properties":{
                                    "title":{"type":"string"},"description":{"type":"string"},
                                    "after":{"type":"array","items":{"type":"integer","minimum":1}},
                                    "priority":{"type":"string","enum":["high","normal","low"]},
                                    "trigger_at":{"type":"string","description":"ISO 8601 with UTC offset"},
                                    "check_after_seconds":{"type":"integer","minimum":0},
                                    "repeat_interval_seconds":{"type":"integer","minimum":0}
                                }}
                            },
                            "title": { "type": "string", "description": "Short title" },
                            "description": {
                                "type": "string",
                                "description": "What the goal involves — context for future ticks"
                            },
                            "deadline": {
                                "type": "string",
                                "description": "ISO 8601 deadline. Omit for none."
                            },
                            "metadata": {
                                "type": "object",
                                "description": "Optional key-value context",
                                "properties": {}
                            }
                        },
                        "required": ["title"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "update_goal",
                    "description": "Update a goal's title, description, deadline, or user_status. Set user_status when the user tells you what they're doing — helps the autonomous check-in decide whether to interrupt.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "goal_id": { "type": "string", "description": "Goal ID" },
                            "title": { "type": "string", "description": "New title" },
                            "description": { "type": "string", "description": "New description" },
                            "deadline": {
                                "type": "string",
                                "description": "ISO 8601, or empty string to remove"
                            },
                            "user_status": {
                                "type": "string",
                                "description": "What the user is doing now (e.g. 'working on it', 'taking a break')"
                            }
                        },
                        "required": ["goal_id"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "get_goal_state",
                    "description": "Get full goal state: tasks, statuses, dependencies, history. Omit goal_id to list all active goals.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "goal_id": {
                                "type": "string",
                                "description": "Goal ID. Omit to list all active goals."
                            }
                        }
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "add_task",
                    "description": "Add a task to a goal. Tasks can depend on other tasks (DAG). Use check_after_seconds for check-back timing, repeat_interval_seconds for habits/routines.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "goal_id": { "type": "string", "description": "Goal ID" },
                            "title": { "type": "string", "description": "Short task title" },
                            "description": {
                                "type": "string",
                                "description": "What the task involves — context for the agent"
                            },
                            "priority": {
                                "type": "string",
                                "enum": ["high", "normal", "low"],
                                "description": "Default: normal"
                            },
                            "check_after_seconds": {
                                "type": "integer",
                                "description": "Seconds before checking if user did it (default: 300). Used for relative timing."
                            },
                            "repeat_interval_seconds": {
                                "type": "integer",
                                "description": "Auto-repeat: on confirm, task resets and checks back after this many seconds. 0 = one-time. 86400 = daily, 604800 = weekly."
                            },
                            "trigger_at": {
                                "type": "string",
                                "description": "Absolute time to fire this task, in ISO 8601 with timezone (e.g. '2026-07-25T10:00:00+06:00'). Use get_current_time to get the user's local time, then set this to the exact target time. This time takes precedence over soft delays. For repeating tasks, next trigger_at is auto-computed as this + repeat_interval_seconds."
                            },
                            "depends_on": {
                                "type": "array",
                                "items": { "type": "string" },
                                "description": "Task IDs this depends on. Won't start until all are confirmed."
                            },
                            "order_index": {
                                "type": "integer",
                                "description": "Position in list. Omit to append."
                            }
                        },
                        "required": ["goal_id", "title"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "update_task",
                    "description": "Update task properties (title, description, priority, timing, retries, repeat, order). Setting trigger_at re-arms a notified task.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "task_id": { "type": "string", "description": "Task ID" },
                            "title": { "type": "string", "description": "New title" },
                            "description": { "type": "string", "description": "New description" },
                            "priority": {
                                "type": "string",
                                "enum": ["high", "normal", "low"],
                                "description": "New priority"
                            },
                            "check_after_seconds": {
                                "type": "integer",
                                "description": "New check-back interval (seconds)"
                            },
                            "max_retries": {
                                "type": "integer",
                                "description": "Max check-backs before giving up"
                            },
                            "repeat_interval_seconds": {
                                "type": "integer",
                                "description": "0 = one-time, 86400 = daily, 604800 = weekly"
                            },
                            "trigger_at": {
                                "type": "string",
                                "description": "Absolute time to fire, ISO 8601 with timezone (e.g. '2026-07-25T10:00:00+06:00'). Set to empty string to clear."
                            },
                            "order_index": {
                                "type": "integer",
                                "description": "New position in list (0 = first)"
                            }
                        },
                        "required": ["task_id"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "update_task_status",
                    "description": "Change a task's status: planned, notified, checking, confirmed, skipped, failed. Use user_response to record what the user said.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "task_id": { "type": "string", "description": "Task ID" },
                            "status": {
                                "type": "string",
                                "enum": ["planned", "notified", "checking", "confirmed", "skipped", "failed"],
                                "description": "New status"
                            },
                            "user_response": {
                                "type": "string",
                                "description": "What the user said, if applicable"
                            }
                        },
                        "required": ["task_id", "status"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "remove_task",
                    "description": "Remove a task from its goal.",
                    "parameters": {
                        "type": "object",
                        "properties": { "task_id": { "type": "string", "description": "Task ID" } },
                        "required": ["task_id"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "manage_dependency",
                    "description": "Add or remove a dependency between tasks. The dependent task won't start until its dependency is confirmed or explicitly skipped.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "action": {
                                "type": "string",
                                "enum": ["add", "remove"],
                                "description": "Add or remove the dependency"
                            },
                            "task_id": { "type": "string", "description": "Task that waits" },
                            "depends_on_task_id": {
                                "type": "string",
                                "description": "Task that must be done first"
                            }
                        },
                        "required": ["action", "task_id", "depends_on_task_id"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "manage_goal",
                    "description": "Pause or resume check-ins, complete a finished goal, or abandon at the user’s request.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "action": {
                                "type": "string",
                                "enum": ["complete", "abandon","pause","resume"],
                                "description": "Complete = achieved. Abandon = can't achieve or irrelevant."
                            },
                            "goal_id": { "type": "string", "description": "Goal ID" },
                            "reason": { "type": "string", "description": "Why (for abandon)" }
                        },
                        "required": ["action", "goal_id"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "stop_autonomous",
                    "description": "Stop the autonomous loop for a goal.",
                    "parameters": {
                        "type": "object",
                        "properties": { "goal_id": { "type": "string", "description": "Goal ID" } },
                        "required": ["goal_id"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "read_skill",
                    "description": "Load the full instructions for one enabled skill after its title and description clearly match the user's request or the active autonomous task. Do not load unrelated skills.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "skill_id": {
                                "type": "string",
                                "description": "ID from the available skills index"
                            }
                        },
                        "required": ["skill_id"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "propose_new_skill",
                    "description": "Create a pending proposal for a reusable new skill. It is not active until the user reviews and approves it in the Android app.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "title": { "type": "string", "description": "Human-readable skill name" },
                            "description": {
                                "type": "string",
                                "description": "What the skill does and when to use it"
                            },
                            "instructions": {
                                "type": "string",
                                "description": "Complete reusable instructions for the skill"
                            },
                            "reason": {
                                "type": "string",
                                "description": "Why this proposed skill would improve future work"
                            }
                        },
                        "required": ["title", "description", "instructions", "reason"]
                    }
                }
            }),
            json!({
                "type": "function",
                "function": {
                    "name": "propose_skill_edit",
                    "description": "Create a pending replacement proposal for an existing skill. Call read_skill for this exact skill first. The proposal is not active until the user reviews and approves it in the Android app.",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "skill_id": {
                                "type": "string",
                                "description": "ID of the skill read during this turn"
                            },
                            "proposed_title": { "type": "string", "description": "Complete replacement title" },
                            "proposed_description": {
                                "type": "string",
                                "description": "Complete replacement description and trigger guidance"
                            },
                            "proposed_instructions": {
                                "type": "string",
                                "description": "Complete replacement instructions"
                            },
                            "reason": {
                                "type": "string",
                                "description": "Specific observed problem and why this edit helps"
                            }
                        },
                        "required": [
                            "skill_id",
                            "proposed_title",
                            "proposed_description",
                            "proposed_instructions",
                            "reason"
                        ]
                    }
                }
            }),
        ]
    })
}

pub fn resolve_tools(mode: &str, semantic_enabled: bool) -> Vec<Value> {
    all_tools()
        .iter()
        .filter(|tool| {
            let name = tool["function"]["name"].as_str().unwrap_or("");
            if !semantic_enabled && name == "recall" {
                return false;
            }
            if mode == "scheduled" {
                return scheduled_read(name);
            }
            if mode == "chat" {
                return CHAT_MODE_TOOLS.contains(&name);
            }
            true
        })
        .cloned()
        .collect()
}

pub fn scheduled_read(name: &str) -> bool {
    matches!(
        name,
        "get_goal_state" | "read_skill" | "list_notes" | "browse" | "recall"
    )
}
