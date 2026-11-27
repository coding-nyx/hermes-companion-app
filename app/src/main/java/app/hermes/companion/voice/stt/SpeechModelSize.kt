package app.hermes.companion.voice.stt

/** Download size shown in Settings and on the voice start sheet, e.g. "661 MB". */
internal val SpeechModelSize: String get() = ModelInstaller.mb(SpeechModels.parakeet.totalBytes)
