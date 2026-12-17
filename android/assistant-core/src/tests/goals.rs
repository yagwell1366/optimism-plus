use super::*;
use crate::storage::now_ms;
use chrono::{DateTime, Utc};

fn at(ms: i64) -> String {
    DateTime::<Utc>::from_timestamp_millis(ms)
        .unwrap()
        .to_rfc3339()
}

#[test]
fn atomic_diamond_plan_rejects_cycles_and_blocks_failed_dependencies() {
    let (_dir, rt) = new_runtime(MockTransport::new());
    let goals = &rt.goals;
    assert!(goals
        .create_plan(
            "Broken",
            "",
            0,
            None,
            Some(&json!([
                {"title":"First"},{"title":"Invalid","after":[2]}
            ]))
        )
        .is_err());
    assert!(goals.get_active_goals().unwrap().is_empty());
    let plan = goals
        .create_plan(
            "Launch",
            "",
            0,
            None,
            Some(&json!([
                {"title":"Draft"},{"title":"Edit","after":[1]},
                {"title":"Test","after":[1]},{"title":"Ship","after":[2,3]}
            ])),
        )
        .unwrap();
    let id = plan["id"].as_str().unwrap();
    let step = |i: usize| plan["task_ids"][i].as_str().unwrap();
    assert!(goals.add_dependency(step(0), step(3)).is_err());
    assert!(goals.add_dependency(step(0), "unknown").is_err());
    assert!(goals.remove_task(step(0)).is_err());
    assert_eq!(goals.get_ready_tasks(id).unwrap().len(), 1);
    goals
        .update_task_status(step(0), "confirmed", None)
        .unwrap();
    assert_eq!(goals.get_ready_tasks(id).unwrap().len(), 2);
    goals
        .update_task_status(step(1), "confirmed", None)
        .unwrap();
    goals.update_task_status(step(2), "failed", None).unwrap();
    assert!(goals.get_ready_tasks(id).unwrap().is_empty());
    goals
        .update_task_status(step(2), "confirmed", None)
        .unwrap();
    assert_eq!(goals.get_ready_tasks(id).unwrap()[0]["title"], "Ship");
}

#[test]
fn clocks_and_goal_delays_are_independent_and_claim_survives_restart() {
    let (dir, rt) = new_runtime(MockTransport::new());
    let now = now_ms();
    let g = rt
        .goals
        .create_plan(
            "Scheduled",
            "",
            0,
            None,
            Some(&json!([
                {"title":"Call","trigger_at":at(now+120000)}
            ])),
        )
        .unwrap();
    let id = g["id"].as_str().unwrap();
    let plan = |t, claim| rt.scheduler.plan_at(&rt.goals, claim, t).unwrap();
    rt.scheduler.defer(id, 60).unwrap();
    assert!(!plan(now + 90000, false)["ready"].as_bool().unwrap());
    rt.scheduler.defer(id, 3600).unwrap();
    assert_eq!(plan(now, false)["timer_delay"], 120000);
    rt.goals
        .create_plan(
            "Other",
            "",
            0,
            None,
            Some(&json!([
                {"title":"Read","check_after_seconds":30}
            ])),
        )
        .unwrap();
    assert_eq!(plan(now + 60000, false)["title"], "Read");
    assert_eq!(plan(now + 120000, true)["title"], "Call");
    let reopened =
        crate::storage::scheduler::SchedulerStore::open(&dir.path().join("scheduler.db")).unwrap();
    assert_eq!(
        reopened.plan_at(&rt.goals, false, now + 120001).unwrap()["title"],
        "Read"
    );
}

#[test]
fn rank_by_urgency_priority_and_time_and_reject_stale_delivery() {
    let (_dir, rt) = new_runtime(MockTransport::new());
    let now = now_ms();
    rt.goals
        .create_plan(
            "Later",
            "",
            0,
            None,
            Some(&json!([
                {"title":"Later","check_after_seconds":0,"priority":"high"}
            ])),
        )
        .unwrap();
    let goal = rt
        .goals
        .create_plan(
            "Soon",
            "",
            now + 10000,
            None,
            Some(&json!([
                {"title":"Second","check_after_seconds":0,"priority":"low"},
                {"title":"First","check_after_seconds":0,"priority":"normal"}
            ])),
        )
        .unwrap();
    let plan = rt.plan(true).unwrap();
    assert_eq!(plan["title"], "First");
    let send = || {
        rt.request("POST", "/device/outreach", &plan.to_string())
            .unwrap()["accepted"]
            .as_bool()
            .unwrap()
    };
    let gid = goal["id"].as_str().unwrap();
    rt.scheduler.pause_goal(gid).unwrap();
    assert!(!send());
    rt.scheduler.resume_goal(gid).unwrap();
    rt.goals
        .update_task_status(plan["task_id"].as_str().unwrap(), "confirmed", None)
        .unwrap();
    assert!(!send());
    assert_eq!(rt.plan(false).unwrap()["title"], "Later");
}

#[test]
fn bounded_backoff_and_snooze_do_not_infer_completion() {
    let (_dir, rt) = new_runtime(MockTransport::new());
    let g = rt
        .goals
        .create_plan(
            "Practice",
            "",
            0,
            None,
            Some(&json!([
                {"title":"Play","check_after_seconds":0}
            ])),
        )
        .unwrap();
    let gid = g["id"].as_str().unwrap();
    let id = g["task_ids"][0].as_str().unwrap();
    let plan = rt.plan(true).unwrap();
    let send = || {
        rt.request("POST", "/device/outreach", &plan.to_string())
            .unwrap()["accepted"]
            .as_bool()
            .unwrap()
    };
    assert!(send());
    assert!(!send());
    let now = now_ms();
    let next = |ms| rt.scheduler.plan_at(&rt.goals, false, now + ms).unwrap();
    assert_eq!(next(500000)["ready"], false);
    assert_eq!(next(610000)["reason"], "follow_up");
    rt.goals.update_task_status(id, "checking", None).unwrap();
    assert_eq!(next(610000)["ready"], false);
    assert_eq!(next(1210000)["ready"], true);
    for _ in 0..2 {
        rt.goals.update_task_status(id, "checking", None).unwrap();
    }
    assert_eq!(next(8000000)["ready"], false);
    assert_eq!(
        rt.goals.get_task(id).unwrap().unwrap()["status"],
        "checking"
    );
    rt.request(
        "PUT",
        &format!("/goals/{gid}/tasks/{id}"),
        &json!({"trigger_at":at(now+40000)}).to_string(),
    )
    .unwrap();
    assert_eq!(next(39999)["ready"], false);
    assert_eq!(next(40000)["reason"], "scheduled");
}

#[test]
fn late_recurring_confirmation_preserves_phase() {
    let (_dir, rt) = new_runtime(MockTransport::new());
    let now = now_ms();
    let g=rt.goals.create_plan("Daily","",0,None,Some(&json!([
        {"title":"Practice","trigger_at":at(now-4*86400000-5000),"repeat_interval_seconds":86400}
    ]))).unwrap();
    let id = g["task_ids"][0].as_str().unwrap();
    let task = rt
        .goals
        .update_task_status(id, "confirmed", Some("done"))
        .unwrap()
        .unwrap();
    assert_eq!(task["status"], "planned");
    assert_eq!(task["trigger_at"], at(now + 86400000 - 5000));
}

#[test]
fn scheduled_model_cannot_mutate_and_silence_is_not_spoken() {
    let transport = MockTransport::new();
    let (_dir, rt) = new_runtime(transport.clone());
    let n = AtomicUsize::new(0);
    *transport.on_stream.lock() = Some(Box::new(move |_, payload, event| {
        assert!(!payload["tools"].to_string().contains("create_goal"));
        if n.fetch_add(1, Ordering::SeqCst) == 0 {
            event(StreamEvent::Done {
                tool_calls: Some(vec![json!({
                    "id":"bad", "type":"function","function":{"name":"create_goal","arguments":"{\"title\":\"unwanted\"}"}
                })]),
                error: None,
            });
        } else {
            assert!(payload["messages"].to_string().contains("read-only"));
            event(StreamEvent::Content("SILENT [NEXT_WAKE:3600]".into()));
            event(StreamEvent::Done {
                tool_calls: None,
                error: None,
            });
        }
        Ok(())
    }));
    let output = collect_stream(
        &rt,
        "/v2/autonomous/stream",
        &json!({"provider":"openrouter","api_key":"fake","task_state":"{}"}),
    );
    let result: Value =
        serde_json::from_str(output.last().unwrap().strip_prefix("RESULT:").unwrap()).unwrap();
    assert_eq!(result["next_wake_seconds"], 3600);
    assert_eq!(result["text"], "");
    assert!(rt.goals.get_active_goals().unwrap().is_empty());
}

#[test]
fn repeated_model_plan_call_is_idempotent() {
    let transport = MockTransport::new();
    let (_dir, rt) = new_runtime(transport.clone());
    let n = AtomicUsize::new(0);
    *transport.on_stream.lock() = Some(Box::new(move |_, payload, event| {
        let index = n.fetch_add(1, Ordering::SeqCst);
        if index < 2 {
            let args = json!({"title":"Write","tasks":[{"title":"Outline"},{"title":"Draft","after":[1]}]});
            event(StreamEvent::Done {
                tool_calls: Some(vec![json!({
                    "id":format!("call-{index}"),"type":"function","function":{"name":"create_goal","arguments":args.to_string()}
                })]),
                error: None,
            });
        } else {
            let results: Vec<_> = payload["messages"]
                .as_array()
                .unwrap()
                .iter()
                .filter(|m| m["role"] == "tool")
                .collect();
            assert_eq!(results[0]["content"], results[1]["content"]);
            event(StreamEvent::Content("Start with the outline.".into()));
            event(StreamEvent::Done {
                tool_calls: None,
                error: None,
            });
        }
        Ok(())
    }));
    let output = collect_stream(
        &rt,
        "/v2/chat/stream",
        &json!({"provider":"openrouter","api_key":"fake","user_message":"Plan my writing"}),
    );
    assert!(output.last().unwrap().contains("Start with the outline"));
    let goals = rt.goals.get_active_goals().unwrap();
    assert_eq!(goals.len(), 1);
    assert_eq!(
        rt.goals
            .get_tasks_for_goal(goals[0]["id"].as_str().unwrap())
            .unwrap()
            .len(),
        2
    );
}

#[test]
fn prioritize_unblocking_and_bind_buttons_to_one_revision() {
    let (_dir, rt) = new_runtime(MockTransport::new());
    let plan=rt.goals.create_plan("Build","",0,None,Some(&json!([
        {"title":"Other","check_after_seconds":0},{"title":"Dependency","check_after_seconds":0},
        {"title":"Report","after":[2]}, {"title":"Demo","after":[2]}
    ]))).unwrap();
    let next = rt.plan(true).unwrap();
    assert_eq!(next["title"], "Dependency");
    assert_eq!(next["unlocks"], 2);
    let receipt = rt
        .request("POST", "/device/outreach", &next.to_string())
        .unwrap();
    let path = format!(
        "/goals/{}/tasks/{}/action",
        plan["id"].as_str().unwrap(),
        next["task_id"].as_str().unwrap()
    );
    let action = |name: &str| {
        rt.request(
            "POST",
            &path,
            &json!({"action":name,"revision":receipt["revision"]}).to_string(),
        )
        .unwrap()["accepted"]
            .clone()
    };
    assert_eq!(action("snooze"), true);
    assert_eq!(action("confirmed"), false);
    let timer = rt.plan(false).unwrap()["timer_delay"].as_i64().unwrap();
    assert!((890000..=901000).contains(&timer));
}

#[test]
fn snoozing_a_habit_does_not_shift_tomorrow() {
    let (_dir, rt) = new_runtime(MockTransport::new());
    let now = now_ms();
    let g = rt
        .goals
        .create_plan(
            "Daily",
            "",
            0,
            None,
            Some(&json!([
                {"title":"Practice","trigger_at":at(now-3600000),"repeat_interval_seconds":86400}
            ])),
        )
        .unwrap();
    let id = g["task_ids"][0].as_str().unwrap();
    let gid = g["id"].as_str().unwrap();
    let revision = rt.goals.get_task(id).unwrap().unwrap()["updated_at"]
        .as_i64()
        .unwrap();
    rt.goals
        .apply_action(gid, id, revision, "snooze")
        .unwrap()
        .unwrap();
    let task = rt
        .goals
        .update_task_status(id, "confirmed", Some("done"))
        .unwrap()
        .unwrap();
    assert_eq!(task["trigger_at"], at(now + 86400000 - 3600000));
}
