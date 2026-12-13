package com.harkphone.app

/**
 * Suraksha guard: banking / payment / authenticator / password-manager
 * apps ke saamne hone par screen, tap, type, scroll aur screenshot mana.
 * Unki notifications bhi suchi me nahi aati (OTP wahi se leak hota hai),
 * unpar reply bhi mana, aur unhe open_app se kholna bhi mana.
 *
 * Jaach package naam ke aam tukdo se hoti hai, isliye nayi bank app bhi
 * aam taur par pakdi jati hai. Ye suchi yahi badhai ja sakti hai.
 */
object Guard {

    private val BLOCKED_TUKDE: List<String> = listOf(
        // Payment / UPI / wallet
        "paytm", "phonepe", "gpay", "googlepay", "bhim", "upi",
        "paypal", "walletnfcrel", "mobikwik", "freecharge", "amazonpay",
        // Bank aam shabd + bade Bharatiya bank
        "bank", "banking", "netbanking", "onlinesbi", "sbi",
        "hdfc", "icici", "axis", "kotak", "idfc", "pnb", "baroda",
        "canara", "unionbank", "indusind", "federal", "rbl", "yesbank",
        "bandhan", "aubank", "au.bank", "idbi", "centralbank",
        "indianbank", "karnataka",
        // Trading / crypto (paisa wahi hai)
        "zerodha", "groww", "upstox", "angelone",
        "coinbase", "binance", "metamask", "trustwallet", "wazirx", "coindcx",
        // Authenticator / OTP
        "authenticator", "authy", "andotp", "freeotp", "aegis",
        "microsoft.authenticator", "google.android.apps.authenticator2",
        // Password manager
        "1password", "bitwarden", "lastpass", "keepass", "dashlane",
        "nordpass", "protonpass", "enpass", "keeper", "passwordmanager"
    )

    fun isBlocked(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val pkg = packageName.lowercase()
        return BLOCKED_TUKDE.any { tukda -> pkg.contains(tukda) }
    }

    /** Saamne wali app band suchi me ho to saaf error phenko. */
    fun checkCurrentApp(currentPackage: String?, kaam: String) {
        if (isBlocked(currentPackage)) {
            throw CommandException(
                "Mana hai: saamne surakshit app hai ($currentPackage). " +
                    "Banking/payment/password app par $kaam nahi hoga."
            )
        }
    }
}

/**
 * Command fail hone par relay ko yahi sandesh error me jata hai.
 * [details] ho to woh bhi jawab ke result me jata hai
 * (jaise ref na milne par candidates + taaza diff).
 */
class CommandException(
    message: String,
    val details: org.json.JSONObject? = null
) : Exception(message)
