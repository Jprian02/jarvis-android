package com.jp.jarvis

import java.util.Locale

/**
 * Payment and banking apps Jarvis must never control (no tapping, typing, scrolling or reading).
 * Add more package names to [blockedPackages] if you use other money apps.
 */
object Guard {

    private val blockedPackages = setOf(
        "com.google.android.apps.nbu.paisa.user", // Google Pay (India)
        "com.google.android.apps.walletnfcrel",   // Google Wallet
        "com.phonepe.app",                        // PhonePe
        "net.one97.paytm",                        // Paytm
        "com.paytmmoney",                         // Paytm Money
        "in.org.npci.upiapp",                     // BHIM
        "com.dreamplug.androidapp",               // CRED
        "com.mobikwik_new",                       // MobiKwik
        "com.freecharge.android",                 // Freecharge
        "com.fampay.in",                          // FamPay
        "money.super.payments",                   // super.money
        "com.naviapp",                            // Navi
        "com.paypal.android.p2pmobile",           // PayPal
        "com.sbi.lotusintouch",                   // SBI YONO
        "com.sbi.SBIFreedomPlus",                 // SBI YONO Lite
        "com.csam.icici.bank.imobile",            // ICICI iMobile
        "com.snapwork.hdfc",                      // HDFC Bank
        "com.hdfcbank.payzapp",                   // PayZapp
        "com.axis.mobile",                        // Axis Mobile
        "com.msf.kbank.mobile",                   // Kotak
        "com.nextbillion.groww",                  // Groww
        "com.zerodha.kite3",                      // Zerodha Kite
        "com.upstox.pro",                         // Upstox
        "com.Version1",                           // PNB ONE
        "com.infrasoft.uboi",                     // Union Bank
        "money.jupiter",                          // Jupiter
        "indwin.c3.shareapp"                      // slice
    )

    // Catches most other bank, UPI and wallet apps by their package name.
    private val blockedWords = listOf("bank", "paisa", "wallet", "money", "finance", "payment")
    // Short words count only at the start or end of a part, so "cupid" isn't taken for UPI.
    private val shortWords = listOf("upi", "pay", "loan")

    /** Apps you added yourself in settings. */
    @Volatile var extra: Set<String> = emptySet()

    fun isBlocked(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (packageName in blockedPackages || packageName in extra) return true
        val p = packageName.lowercase(Locale.ROOT)
        return blockedWords.any { p.contains(it) } || p.split('.', '_').any { part -> shortWords.any { part.startsWith(it) || part.endsWith(it) } }
    }

    const val REFUSAL = "That's a payment app, so I'm keeping my hands off it. You'll need to do that yourself."
}
