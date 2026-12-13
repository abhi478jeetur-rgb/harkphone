package com.harkphone.app

/**
 * Ek hi jagah saari setting.
 *
 * Elon: relay deploy hone ke baad yahan asal URL bharna hai, jaise
 *   wss://harkphone-relay.<account>.workers.dev/device
 * Hamesha wss:// rakho (ws:// par secret khule me jayega).
 * Jab tak REPLACE-ME hai, app judne ki koshish nahi karega aur
 * screen par saaf bata dega ki URL bharna baaki hai.
 */
object Config {
    const val RELAY_URL = "wss://relay.talonclip.com/device"

    /** Screen tree me zyada se zyada itne node bhejo (jawab halka rahe). */
    const val MAX_SCREEN_NODES = 400

    /** Haal ki notifications me se zyada se zyada itni yaad rakho. */
    const val MAX_NOTIFICATIONS = 50

    /** Screenshot ki chaudi isse zyada nahi (args.max_width se badal sakta hai). */
    const val SCREENSHOT_MAX_WIDTH = 768

    /** Screenshot WebP quality (args.quality se badal sakta hai, adhiktam 80). */
    const val SCREENSHOT_QUALITY = 60

    /**
     * Screenshot jawab ka adhiktam aakar (bytes). Isse bhari nikle to
     * quality/chaudi ghata kar dobara banta hai — base64 jawab relay se
     * poora pahunche, beech me na kate.
     */
    const val SCREENSHOT_MAX_BYTES = 380_000
}
