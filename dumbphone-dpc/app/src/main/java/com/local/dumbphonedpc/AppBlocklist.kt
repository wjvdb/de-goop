package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/** Centralized denylist and dynamic browser detection for package enforcement. */
object AppBlocklist {
    private const val PREFS_NAME = "dumbphone_blocklist"
    private const val KEY_USER_BLOCKED = "user_blocked_packages"

    val DENYLIST_PACKAGES = setOf(
        // Short-form video & visual social media
        "com.google.android.youtube", "com.google.android.apps.youtube.mango", "com.google.android.apps.youtube.music", "com.google.android.youtube.tv",
        "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.ss.android.ugc.aweme", // TikTok/Douyin
        "com.instagram.android", "com.instagram.lite", "com.instagram.barcelona", // Instagram/Threads
        "com.facebook.katana", "com.facebook.lite", // Facebook
        "com.snapchat.android",
        "com.xingin.xhs", // RedNote/Xiaohongshu
        "com.lemon.lvoverseas",         "com.pinterest",
        "com.bereal.ft",
        "com.locket.Locket", "com.locket.locket",
        "journal.lapse.app", "com.lapse.journal",
        "video.like", "sg.bigo.likee",
        "co.triller.droid",
        "com.newsclapper.video",
        "com.upscrolled.android",
        "com.kuaishou.nebula", "com.smile.gifmaker", // Kuaishou
                "io.chingari.app",
        "com.roposo.android",
        "com.fireworktv.firework",
        "com.fanbase.app",
        "com.vsco.cam",
        "com.imgur.mobile",
        "com.ninegag.android.app",
        "mobi.ifunny",
        "com.azarlive.android",
        "com.videochat.livu",

        // Short-form drama / cliffhanger apps
        "com.newleaf.app..android.victor",
        "com.storymatrix.drama",
        "live.shorttv.apps",
        "com.goodshort.drama",
        "com.netshort.drama",
        "com.dramawave.app",
                "com.pocketfm.novel",

        // Live streaming & binge video
        "tv.twitch.android.app",
        "com.kick.mobile",
                "sg.bigo.live",
        "com.sgiggle.production",
        "tv.trovo.android",
        "com.netflix.mediaclient",
        "com.disney.disneyplus",
        "com.hulu.plus",
        "com.wbd.stream", "com.hbo.hbonow",
        "com.amazon.avod.thirdpartyclient",
                "com.peacocktv.peacockandroid",
        "com.cbs.app", "com.cbs.ott",
        "com.crunchyroll.crunchyroid",
        "com.tubitv",
        "tv.pluto.android",
        "com.plexapp.android",
        "com.viki.android", "air.com.viki.android",

        // News & visual card aggregators
        "com.google.android.apps.magazines", // Google News
        "flipboard.app",
                "com.smartnews.android",
        "com.particlenews.newsbreak",
        "com.yahoo.mobile.client.android.yahoo",
        "com.microsoft.amp.apps.bingnews",
        "com.ground.news",
        "com.inkl.app",
        "com.nis.app",
        "com.eterno", "com.newshunt.app",
        "de.axelspringer.yana.zeropage",

        // Chinese, ultra-cheap & gamified shops
        "com.einnovation.temu",
        "com.zzkko",
        "com.alibaba.aliexpresshd",
        "com.contextlogic.wish",
                        "com.joom",
        "com.dhgate.buyermob",
        "com.banggood.client",
        "com.shopee.ph", "com.shopee.my", "com.shopee.id", "com.shopee.th", "com.shopee.vn", "com.shopee.sg",
        "com.lazada.android",
        "com.shopcider.shopcider",

        // Dating & swipe discovery
        "com.tinder",
        "co.hinge.app",
        "com.bumble.app",
        "com.grindrapp.android",
        "com.badoo.mobile",
        "com.okcupid.okcupid",
        "app.hily",
        "co.feeld",
        "com.coffeemeetsbagel",
        "com.getpure.pure",
        "com.match.android.matchmobile",
        "com.weareher.her",
        "enterprise.boo.app", "boo.dating.app",
        "com.ftw_and_co.happn",
        "com.muffin.fruitz",
        "com.taimi.android",
        "com.raya.raya",
        "info.wizzapp",
        "live.yubo",

        // Polymarket & betting
                "com.draftkings.sportsbook", "com.draftkings.dknativermgGP",
        "com.fanduel.android.self",
        "com.bet365Games.shell",
        "com.betmgm.casino.android", "com.betmgm.sports.usa",
        "com.caesars.sportsbook",
        "com.unibet",
        
        // Mobile games (addictive/gacha/loop)
        "com.miHoYo.GenshinImpact", "com.hoyoverse.hkrpgoversea",
        "com.kurogame.wutheringwaves.global",
        "com.HoYoverse.Nap",
        "com.proximabeta.nikke",
        "com.nexon.bluearchive",
        "com.bluepoch.m.en.reverse1999",
        "com.YoStarEN.AzurLane",
        "com.Sunborn.SnqxExilium",
        "com.aisnogames.AshEchoesGlobal",
        "com.aniplex.fategrandorder.en",
        "com.YoStarEN.Arknights",
        "com.com2us.smon.normal.freefull.google.kr.android.common",
        "com.plarium.raidlegends",
        "com.lilithgame.hgame.gp",
        "com.roblox.client",
        "com.supercell.brawlstars",
        "jp.pokemon.pokemontcgp",
        "com.ea.gp.fifamobile", "com.ea.gp.fc24",
        "com.nvsgames.snap",
        "jp.konami.masterduel",
        "com.bandainamcoent.dblegends_ww",
        "com.king.candycrushsaga",
        "com.dreamgames.royalmatch",
        "com.playrix.homescapes",
        "com.playrix.gardenscapes",
        "net.peakgames.toonblast",
        "net.peakgames.amy",
        "com.metacore.merge_mansion",
        "com.magmatic.travel.town",
        "com.block.juggle",
        "com.scopely.monopolygo",
        "com.moonactive.coinmaster",
        "air.com.playtika.slotomania",
        "com.supercell.clashofclans",
        "com.supercell.clashroyale",
        "com.gof.global",
        "com.fun.lastwar.gp",
        "com.lilithgame.roc.gp",
        "com.topgamesinc.evony",
        "com.supercell.hayday",
        "com.playrix.township",
        "com.nianticlabs.pokemongo",
        "jp.co.capcom.mhnow",
        "com.epicgames.fortnite",
        "com.tencent.ig", "com.pubg.imobile",
        "com.activision.callofduty.shooter",
        "com.dts.freefireth", "com.dts.freefiremax",
        "com.levelinfinite.sgameGlobal",
        "com.mobile.legends",
        "com.riotgames.league.wildrift",
        "com.kitkagames.fallbuddies",
        "com.kiloo.subwaysurf",
        "com.nytimes.crossword", "com.nytimes.wordle",

        // AI companion apps
        "ai.character.app",
        "ai.replika.app",
        "ai.nomi",
        "app.kindroid",
        "com.Beauchamp.Messenger.external",
        "com.weaver.app.prod",
        "ai.polybuzz",
        "ai.janitor.app",
        "ai.crushon.app",
        "com.paradot.app",

        // Gamified learning, microlearning & habit apps
        "com.duolingo",
        "com.headway.books",
        "com.deepstash",
        "com.scrolled.app",
        "com.blinkslabs.blinkist.android",
        "com.shortform.app",
        "com.curio.app",
        "com.nibble.app",
        "com.languagedrops.drops.learn.learning.speak.language",
        "com.babbel.mobile.android.en",
        "com.busuu.android.enc",
        "com.memrise.android.memrisecompanion",
        "com.getmimo",
        "org.brilliant.android",
        "no.mobitroll.kahoot.android",
        "com.quizlet.quizletandroid",
        "com.yousician.yousician",
        "com.wonder",
        "com.lumoslabs.lumosity",
        "com.brainbow.peak.app",
        "gen.tech.impulse.android",
        "com.finch.finch",
        "com.habitrpg.android.habitica",
        "com.strava",
        "in.sweatco.app",

        // Tor Browser + Tor Browser Alpha
        "org.torproject.torbrowser",
        "org.torproject.torbrowser_alpha",
        "com.ornet.torbrowser"
    )

    fun getUserBlockedPackages(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_USER_BLOCKED, emptySet())?.toSet() ?: emptySet()
    }

    fun addPermanentBlock(context: Context, packageName: String): Boolean {
        if (packageName == context.packageName || packageName == "com.local.dumbphonedpc") return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = prefs.getStringSet(KEY_USER_BLOCKED, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (!current.add(packageName)) return false
        prefs.edit().putStringSet(KEY_USER_BLOCKED, current).apply()
        return true
    }

    private val DENYLIST_KEYWORDS = listOf(
        "tiktok", "musically", "instagram", "snapchat", "pinterest", "bereal", "be.real",
        "reddit", "tumblr", "twitch", "likee", "triller", "clapper", "bigo.live", "bigolive",
        "livu", "azar", "shortvideo", "shortdrama", "reelshort", "dramabox", "shortmax",
        "goodshort", "netshort", "dramawave", "gammatime", "pocketfm",
        "netflix", "disneyplus", "hulu", "hbomax", "primevideo", "peacocktv", "crunchyroll",
        "tubitv", "plutotv", "viki.rakuten", "flipboard", "smartnews", "newsbreak",
        "inshorts", "dailyhunt", "ground.news", "inkl.app",
        "temu", "shein", "aliexpress", "wish.com", "dhgate", "banggood", "joom", "lazada", "shopcider",
        "tinder", "hinge", "bumble", "grindr", "badoo", "okcupid", "happn", "feeld",
        "coffeemeetsbagel", "datingapp", "matchdating",
        "polymarket", "draftkings", "fanduel", "bet365", "betmgm", "caesars", "unibet", "sportsbook", "casino",
        "genshin", "honkai", "wutheringwaves", "zenless", "nikke", "bluearchive", "reverse1999",
        "azurlane", "girlsfrontline", "pathtonowhere", "fategrandorder", "arknights", "summonerswar",
        "raidlegends", "afkarena", "roblox", "brawlstars", "pokemontcg", "fifamobile", "fc24", "marvelsnap",
        "masterduel", "dblegends", "candycrush", "royalmatch", "homescapes", "gardenscapes", "toonblast",
        "toyblast", "mergemansion", "traveltown", "blockblast", "monopolygo", "coinmaster", "slotomania",
        "clashofclans", "clashroyale", "whiteoutsurvival", "lastwar", "riseofkingdoms", "evony",
        "hayday", "township", "pokemongo", "monsterhunternow", "fortnite", "pubgmobile", "callofdutyshooter",
        "freefire", "honorofkings", "mobilelegends", "wildrift", "stumbleguys", "subwaysurf",
        "wordle", "nytimes.crossword",
        "character.ai", "replika", "kindroid", "talkie", "polybuzz", "janitorai", "crushon", "paradot",
        "duolingo", "headway", "deepstash", "blinkist", "shortform", "curio", "languagedrops", "babbel",
        "busuu", "memrise", "getmimo", "brilliant", "kahoot", "quizlet", "yousician", "lumosity", "peakbrain",
        "impulse", "habitica", "strava", "sweatcoin"
    )

    private val ALLOWLIST_PACKAGES = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.telegram.messenger",
        "org.thoughtcrime.securesms",
        "com.google.android.apps.maps",
        "com.google.android.gm",
        "com.android.vending",
        "com.google.android.apps.messaging",
        "com.spotify.music", // registers https://open.spotify.com handlers; music, not a browser
        "com.android.chrome" // also the System WebView provider on this device; suspending it breaks WebView
    )

    /**
     * Packages that must never be suspended or hidden, or the device is left without a usable
     * home screen, system UI, or setup wizard (the "black screen" failure mode).
     */
    private val PROTECTED_PACKAGES = setOf(
        "com.android.systemui",
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher",
        "com.sec.android.app.launcher",       // Samsung One UI Home
        "com.samsung.android.launcher",
        "com.android.settings",
        "com.android.vending",                // Play Store (default-allow by design)
        "com.google.android.setupwizard",     // Setup wizard components
        "com.sec.android.app.setupwizard",
        "com.samsung.android.setupwizard",
        "com.android.provision",
        "com.google.android.partnersetup",
        "com.google.android.gms",             // Play services — suspending breaks everything
        "com.google.android.gsf"
    )

    fun isProtectedPackage(packageName: String): Boolean = PROTECTED_PACKAGES.contains(packageName)

    fun isAllowlistedPackage(packageName: String): Boolean = ALLOWLIST_PACKAGES.contains(packageName)

    /**
     * Resolve the set of packages registering as HTTP/HTTPS VIEW handlers once per sweep.
     * Previously this query ran inside isBlocked() for every installed package (~300 heavy
     * PackageManager IPC calls on the main thread during provisioning), which ANR'd the
     * setup wizard and left the phone on a black screen.
     */
    fun computeBrowserHandlers(pm: PackageManager): Set<String> {
        val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
        return try {
            pm.queryIntentActivities(browserIntent, PackageManager.MATCH_ALL)
                .mapNotNullTo(mutableSetOf()) { it.activityInfo?.packageName }
        } catch (_: Exception) {
            emptySet()
        }
    }

    /** Single-package check for PACKAGE_ADDED broadcasts (one handler query is acceptable here). */
    fun isBlocked(context: Context, packageName: String): Boolean {
        return isBlocked(packageName, computeBrowserHandlers(context.packageManager), getUserBlockedPackages(context))
    }

    /** Pure check against a precomputed browser-handler set; safe to call in a tight loop. */
    fun isBlocked(packageName: String, browserHandlers: Set<String>, userBlocked: Set<String>): Boolean {
        if (packageName == "com.local.dumbphonedpc") return false
        if (PROTECTED_PACKAGES.contains(packageName)) return false
        if (ALLOWLIST_PACKAGES.contains(packageName)) return false
        if (DENYLIST_PACKAGES.contains(packageName)) return true
        if (userBlocked.contains(packageName)) return true

        val pkgLower = packageName.lowercase()
        if (DENYLIST_KEYWORDS.any { pkgLower.contains(it) }) return true

        // Detect any third-party web browser responding to HTTP/HTTPS intent queries
        return browserHandlers.contains(packageName)
    }

    /**
     * Chrome doubles as the Android System WebView provider on this device (there is no separate
     * WebView package). Suspending it breaks WebView for every app, so it is never suspended —
     * it is hidden from the user instead, which removes it as a usable browser while keeping
     * the WebView provider alive.
     */
    private val HIDE_ONLY_PACKAGES = setOf("com.android.chrome")

    /**
     * Suspend, and hide only third-party apps. Hiding a SYSTEM package makes the features that
     * depend on it vanish silently (e.g. Samsung's gesture navigation option disappeared when a
     * web-link-handling system component got hidden), so system packages are suspended only —
     * that fully blocks them and is trivially reversible.
     */
    fun blockPackages(context: Context, dpm: DevicePolicyManager, admin: ComponentName, packages: Array<String>) {
        if (packages.isEmpty()) return
        val (hideOnly, regular) = packages.partition { HIDE_ONLY_PACKAGES.contains(it) }
        if (regular.isNotEmpty()) {
            try {
                dpm.setPackagesSuspended(admin, regular.toTypedArray(), true)
            } catch (_: Exception) {
                for (pkg in regular) {
                    try {
                        dpm.setPackagesSuspended(admin, arrayOf(pkg), true)
                    } catch (_: Exception) {}
                }
            }
        }
        val pm = context.packageManager
        for (pkg in regular) {
            val isSystem = try {
                (pm.getApplicationInfo(pkg, 0).flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
            } catch (_: Exception) {
                true // unknown package: treat as system (conservative, suspend-only)
            }
            if (isSystem) continue
            try {
                dpm.setApplicationHidden(admin, pkg, true)
            } catch (_: Exception) {}
        }
        for (pkg in hideOnly) {
            // Undo any previous suspension (which broke WebView), then hide instead.
            try {
                dpm.setPackagesSuspended(admin, arrayOf(pkg), false)
            } catch (_: Exception) {}
            try {
                dpm.setApplicationHidden(admin, pkg, true)
            } catch (_: Exception) {}
        }
    }

    /**
     * Undo setApplicationHidden on any system package hidden by older builds, so features
     * that silently vanished (gesture navigation, etc.) come back. Runs in the worker.
     */
    fun unhideSystemPackages(context: Context, dpm: DevicePolicyManager, admin: ComponentName) {
        val pm = context.packageManager
        for (app in pm.getInstalledApplications(0)) {
            if ((app.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0) continue
            if (app.packageName == context.packageName) continue
            try {
                if (dpm.isApplicationHidden(admin, app.packageName)) {
                    dpm.setApplicationHidden(admin, app.packageName, false)
                }
            } catch (_: Exception) {}
        }
    }

    /** Scan all installed packages and suspend/hide everything matching the blocklist. */
    fun enforceAllInstalled(context: Context, dpm: DevicePolicyManager, admin: ComponentName) {
        val pm = context.packageManager
        unhideSystemPackages(context, dpm, admin)

        // Remediate packages that must never be blocked: actively undo any previous
        // suspension/hiding. Without this, allowlisting a package (e.g. Chrome for WebView)
        // only stops future blocking and leaves the old suspension in place forever.
        for (pkg in ALLOWLIST_PACKAGES + PROTECTED_PACKAGES + HIDE_ONLY_PACKAGES) {
            try {
                dpm.setPackagesSuspended(admin, arrayOf(pkg), false)
            } catch (_: Exception) {}
            try {
                dpm.setApplicationHidden(admin, pkg, false)
            } catch (_: Exception) {}
        }
        val browserHandlers = computeBrowserHandlers(pm)
        val userBlocked = getUserBlockedPackages(context)

        // Never touch the package currently resolving as the HOME screen, whatever OEM it is.
        val defaultHome = try {
            pm.resolveActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
        } catch (_: Exception) {
            null
        }

        val toBlock = pm.getInstalledApplications(0)
            .map { it.packageName }
            .filter { it != defaultHome && isBlocked(it, browserHandlers, userBlocked) }
            .distinct()
            .toTypedArray()
        blockPackages(context, dpm, admin, toBlock)
    }
}
