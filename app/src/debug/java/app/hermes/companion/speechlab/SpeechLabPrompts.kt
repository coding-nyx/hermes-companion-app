package app.hermes.companion.speechlab

/**
 * What the user reads aloud. Mixes what people say to agents with the words that break
 * small models: names, tools, numbers, times and very short turns. Ids are stable so
 * recordings and results line up across app updates; append new prompts, never renumber.
 */
internal object SpeechLabPrompts {
    val all: List<LabPrompt> = listOf(
        // Short turns spoken during a call.
        "Yes.",
        "No, stop.",
        "Continue.",
        "Wait, one second.",
        "Okay, go ahead with that.",
        // Bot and host names.
        "Hey knight, what's up?",
        "Ask ash to check my inbox.",
        "Coder, open the release branch.",
        "Switch to the lab host.",
        "Is hub-11 still online?",
        // Technical words.
        "Run journalctl for the Hermes gateway and tell me why it restarted.",
        "Check whether Tailscale is connected on the lab machine.",
        "Open a pull request for the composer fix and request a review.",
        "Show me the git status of the companion repo.",
        "Scale the Kubernetes deployment down to two replicas.",
        "Did the Hands service start on my phone?",
        "Rebase the feature branch on main and push it.",
        "What does the error in the WebSocket log say?",
        // Numbers, dates and times.
        "Remind me at 5:30 pm to call the bank.",
        "Set a timer for 25 minutes.",
        "Schedule the backup for every Sunday at 2 am.",
        "My OTP is 4 8 1 9 2 7.",
        "Book a table for 6 people on the 14th of December.",
        "The build took 3 minutes and 42 seconds.",
        "Transfer 2,500 rupees to Priya.",
        // Names and places.
        "Message Raj Kumar that I'll be late by fifteen minutes.",
        "What's the weather in Chennai tomorrow?",
        "Find flights from Bangalore to Delhi next Friday.",
        "Add Anitha's birthday to my calendar.",
        // Everyday requests.
        "Summarise my unread emails from today.",
        "Read me the last message from the team group.",
        "Turn on do not disturb until 8 in the morning.",
        "Play some music while I work.",
        "What's on my calendar this afternoon?",
        // Longer free-form turns.
        "I want you to go through yesterday's meeting notes and pull out every action item that was assigned to me.",
        "Can you explain, in simple terms, why the voice call keeps cutting off after a few minutes?",
        "Before you change anything, tell me exactly which files you are going to edit and why.",
        "Draft a short reply saying thanks for the update, and that I will review the document by Monday evening.",
        "Actually, never mind the last request; just give me a two line summary instead.",
        "Please don't send that yet, I want to read it once more before it goes out.",
    ).mapIndexed { index, text -> LabPrompt(index + 1, text) }
}

internal data class LabPrompt(val id: Int, val text: String) {
    val key get() = "p%02d".format(id)
}
