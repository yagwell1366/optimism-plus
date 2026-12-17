package com.ayaf.personalassistant.data.goals

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class TaskStateDb(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "task_state.db"
        private const val DB_VERSION = 2

        const val TABLE_GOALS = "goals"
        const val TABLE_TASKS = "tasks"
        const val TABLE_TASK_EVENTS = "task_events"
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE $TABLE_GOALS (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                description TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'active',
                created_at INTEGER NOT NULL,
                deadline INTEGER NOT NULL DEFAULT 0,
                completed_at INTEGER NOT NULL DEFAULT 0,
                metadata TEXT NOT NULL DEFAULT '{}'
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE $TABLE_TASKS (
                id TEXT PRIMARY KEY,
                goal_id TEXT NOT NULL,
                title TEXT NOT NULL,
                description TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'planned',
                priority TEXT NOT NULL DEFAULT 'normal',
                order_index INTEGER NOT NULL DEFAULT 0,
                depends_on TEXT NOT NULL DEFAULT '',
                check_after_seconds INTEGER NOT NULL DEFAULT 300,
                repeat_interval_seconds INTEGER NOT NULL DEFAULT 0,
                notified_at INTEGER NOT NULL DEFAULT 0,
                checked_at INTEGER NOT NULL DEFAULT 0,
                retry_count INTEGER NOT NULL DEFAULT 0,
                max_retries INTEGER NOT NULL DEFAULT 3,
                user_response TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                FOREIGN KEY (goal_id) REFERENCES $TABLE_GOALS(id) ON DELETE CASCADE
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE $TABLE_TASK_EVENTS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id TEXT NOT NULL,
                event_type TEXT NOT NULL,
                event_data TEXT NOT NULL DEFAULT '{}',
                timestamp INTEGER NOT NULL,
                FOREIGN KEY (task_id) REFERENCES $TABLE_TASKS(id) ON DELETE CASCADE
            )
        """.trimIndent())

        db.execSQL("CREATE INDEX idx_tasks_goal_id ON $TABLE_TASKS(goal_id)")
        db.execSQL("CREATE INDEX idx_tasks_status ON $TABLE_TASKS(status)")
        db.execSQL("CREATE INDEX idx_events_task_id ON $TABLE_TASK_EVENTS(task_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN repeat_interval_seconds INTEGER NOT NULL DEFAULT 0")
        }
    }
}
