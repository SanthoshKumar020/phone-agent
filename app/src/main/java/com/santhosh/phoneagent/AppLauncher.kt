package com.santhosh.phoneagent

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

object AppLauncher {

    /** Well-known packages first (fast + reliable), then label search. */
    private val known = mapOf(
        "whatsapp" to "com.whatsapp",
        "zomato" to "com.application.zomato",
        "chatgpt" to "com.openai.chatgpt",
        "chat gpt" to "com.openai.chatgpt",
        "youtube" to "com.google.android.youtube",
        "instagram" to "com.instagram.android",
        "chrome" to "com.android.chrome",
        "gmail" to "com.google.android.gm",
        "maps" to "com.google.android.apps.maps",
        "google maps" to "com.google.android.apps.maps",
        "spotify" to "com.spotify.music",
        "telegram" to "org.telegram.messenger",
        "phone" to "com.google.android.dialer",
        "camera" to "com.oplus.camera",
        "settings" to "com.android.settings",
        "swiggy" to "in.swiggy.android",
        "gpay" to "com.google.android.apps.nbu.paisa.user",
        "google pay" to "com.google.android.apps.nbu.paisa.user",
        "phonepe" to "com.phonepe.app",
        "paytm" to "net.one97.paytm",
        "amazon" to "in.amazon.mShop.android.shopping",
        "flipkart" to "com.flipkart.android",
        "linkedin" to "com.linkedin.android",
        "naukri" to "naukriApp.appModules.login"
    )

    fun launchByPackage(ctx: Context, pkg: String): Boolean {
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            LogBus.log("Launched $pkg")
            true
        } catch (e: Exception) {
            LogBus.log("Launch failed $pkg: ${e.message}")
            false
        }
    }

    /** Open an app by spoken name. Returns true if something was launched. */
    fun openApp(ctx: Context, spokenName: String): Boolean {
        val name = spokenName.lowercase().trim()
        known[name]?.let { if (launchByPackage(ctx, it)) return true }
        known.entries.firstOrNull { name.contains(it.key) || it.key.contains(name) }?.let {
            if (launchByPackage(ctx, it.value)) return true
        }
        // Search installed launcher apps by label (fuzzy: contains / startsWith).
        val pm = ctx.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = try {
            pm.queryIntentActivities(main, PackageManager.MATCH_ALL)
        } catch (_: Exception) {
            emptyList()
        }
        val scored = apps.map { info ->
            val label = info.loadLabel(pm).toString().lowercase()
            val score = when {
                label == name -> 100
                label.startsWith(name) -> 80
                name.startsWith(label) -> 70
                label.contains(name) -> 60
                name.contains(label) -> 50
                else -> 0
            }
            Triple(score, label, info.activityInfo.packageName)
        }.filter { it.first > 0 }.sortedByDescending { it.first }

        val best = scored.firstOrNull() ?: run {
            LogBus.log("App not found: $spokenName")
            return false
        }
        LogBus.log("App match '$spokenName' -> ${best.second} (${best.third})")
        return launchByPackage(ctx, best.third)
    }
}
