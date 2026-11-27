package app.hermes.companion.settings

/** What the speech model's download controls can do. One bundle so screens do not each thread five callbacks. */
data class SpeechModelActions(
    /** Starts the download, asking first on mobile data. */
    val download: () -> Unit = {},
    val cancel: () -> Unit = {},
    val remove: () -> Unit = {},
    /** "Download" in answer to the mobile-data question. */
    val confirmMobileData: () -> Unit = {},
    /** "Wait for Wi-Fi" in answer to the mobile-data question. */
    val waitForWifi: () -> Unit = {},
) {
    companion object { val None = SpeechModelActions() }
}
