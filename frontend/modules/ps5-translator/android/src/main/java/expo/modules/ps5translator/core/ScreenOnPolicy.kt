package expo.modules.ps5translator.core

internal object ScreenOnPolicy {
  fun active(preference: Boolean, foreground: Boolean, remoteStreaming: Boolean,
             remoteError: Boolean, screenRunning: Boolean, hasCapture: Boolean): Boolean =
    preference && foreground && ((remoteStreaming && !remoteError) || (screenRunning && hasCapture))
}
