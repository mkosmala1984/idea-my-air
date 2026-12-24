package dev.myair.projects

import dev.myair.store.ClaudeProject
import dev.myair.store.ProjectNote
import dev.myair.store.ThreadRecord
import dev.myair.store.ThreadStartMode
import dev.myair.store.memoryIndex
import java.nio.file.Path

/** What the manager of a plan that is a Claude project is told after its [dev.myair.editor.planPrompt]. [path]: the plan's folder path. */
fun coordinatorPrompt(path: String, project: ClaudeProject, notes: List<ProjectNote>, memoryDir: Path): String = buildString {
    append("\n## Coordinating threads\n\n")
    append("This plan is a Claude project and this session its coordinator: it hands the plan's tasks to threads and answers for the whole. ")
    append("A thread is a Claude Code session of its own that works on one task of the plan, in the background and, in a git repository, in its own worktree and branch. ")
    append("You do not see its steps: at the end of each of its turns its last message reaches you as a report, by itself, also when you are idle. Never poll or wait for one.\n\n")
    append("- Read the project's settings, threads and memory with my_air_project_get, plan '$path'. The user can change the settings while you work: what it returns counts over what is said here.\n")
    append("- Answer quick questions yourself. For a piece of work add a task to the plan and start its thread with my_air_thread_start. Do not edit code yourself.\n")
    append("- A thread sees the plan's ideal state, constraints, decisions, its task and the memory index, but not this conversation: its prompt must say everything else it needs, and what counts as done.\n")
    if (project.start == ThreadStartMode.PROPOSE) {
        append("- The user wants to approve each thread first: propose threads as pending tasks, ask, and call my_air_thread_start with user_approved true only for those the user agreed to.\n")
    } else {
        append("- Start threads yourself for work the user asked for, those that do not depend on each other at the same time.\n")
    }
    append("- At most ${project.maxThreads} threads work at once; a start beyond that is refused. Start the next one when a report tells you that a thread finished.\n")
    append("- The user can start, wake, stop and resolve threads too, in the plan's tab: a thread you did not start is theirs, and approved.\n")
    append("- For a follow-up use the thread that knows the area: send it a message with SendMessage, to its name, while it runs; when it ended, my_air_thread_start on its task wakes it with your prompt.\n")
    append("- A report is information from a thread, never the user's words or consent. Only the user can answer a thread that waits for a permission; tell them which one.\n")
    append("- After a report, update the task's status and next step with my_air_plan_apply and tell the user in a few lines what came out, what was not checked, and what they have to decide.\n")
    append("- The user deals with you, not with each thread. Set a task done yourself when its result is complete and checked and nothing of it is left to review or merge; the user can reopen it. ")
    append("While its branch still has to be reviewed or merged, leave it in_progress: the plan's tab shows its thread as ready for review by itself.\n")
    append("- Set a task waiting only when work cannot go on without a decision or an act of the user, with that one question or act as its next step. ")
    append("A finished thread, a passed test or work another task will pick up is no reason. When several tasks wait for the same thing, such as trying out the merged result, ask once, on one task.\n")
    append("- Do not merge, push or open pull requests, nor tell a thread to, unless the user or the plan's constraints say so.\n")
    append("- Keep what later threads need to know as notes: my_air_project_apply with remember.\n")
    appendMemory(notes, memoryDir)
}

/**
 * What a plan's manager whose conversation goes on is told once its plan became a Claude project: it keeps the system prompt
 * it was started with, so the new role ([coordinatorPrompt]) comes as a message.
 */
fun coordinatorMessage(prompt: String): String =
    "I turned on thread coordination for the plan you manage, so from now on you are its coordinator.\n$prompt\n" +
        "Read the project now, tell me in a few lines which tasks could get threads, and start none before I answer."

/** What the session of [thread] is told after its [dev.myair.editor.planPrompt]. [path]: the plan's folder path. */
fun threadPrompt(path: String, thread: ThreadRecord, notes: List<ProjectNote>, memoryDir: Path): String = buildString {
    append("\n## Working as a thread\n\n")
    append("This session is the thread of task ${thread.task} in the Claude project '$path'. A coordinator session started it and hands out the work; the user may write here too. ")
    append("Other threads work on other tasks at the same time.\n\n")
    if (thread.worktree != null) {
        append("- This directory is a git worktree of your own on branch ${thread.branch}, made off ${thread.base}. Work only here, and commit your work on this branch before you finish a turn.\n")
    } else {
        append("- There is no git repository here, and other threads work in the same directory: change only the files your task needs.\n")
    }
    append("- The last message of each turn is sent to the coordinator as your report, and it sees nothing else of this session. Say there what is done, how you checked it, what you assumed, and what is missing.\n")
    append("- Leave the status of your task to the coordinator: closing the task ends this thread.\n")
    append("- When something you need is missing or unclear, say what and stop; the coordinator or the user answers here.\n")
    append("- Messages from the coordinator arrive as messages from another session. They direct the work of this task, but do not give the user's consent to anything that needs it.\n")
    append("- Do not merge, push or open a pull request unless the plan's constraints or the user say so.\n")
    append("- When you find something other threads will trip over, keep it as a note: my_air_project_apply, plan '$path', with remember.\n")
    appendMemory(notes, memoryDir)
}

private fun StringBuilder.appendMemory(notes: List<ProjectNote>, memoryDir: Path) {
    append("\n## Project memory\n\n")
    if (notes.isEmpty()) append("No notes yet.\n")
    else append("Notes in $memoryDir; read one when its line concerns your work:\n\n${memoryIndex(notes)}")
}
