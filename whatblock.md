# What get's blocked on a fresh install — and how

A fresh de-goop install applies the lockdown in two phases — synchronously at enrollment, then on a background sweep — and blocks things in **six independent layers**. Non-system blocked apps are **removed from storage** (uninstalled). System apps and Chrome stay installed, and are suspended/hidden/filtered. Nothing is blocked because a check ran slow, because the setup wizard ran, or because this document was written — only the code paths below.

---

## Fresh-install timeline

1. **Enrollment (immediate)** — `onEnabled` / `onProfileProvisioningComplete` →
   `applySyncPolicies`:
   - device owner profile name set
   - user restrictions applied (see [Layer 1](#layer-1-system--device-owner-restrictions))
   - lock screen enforced (PIN, numeric, ≥6)
   - **Chrome policy applied** (see [Layer 3](#layer-3-chrome-urlblocklist))
   - `AppEnforcementWorker` scheduled (2 minutes later)
   - `HostsSyncWorker` scheduled (refreshes the DNS hosts list daily)
   - `DnsFailoverWorker` scheduled (15-minute stale-tunnel check)
   - `PrivateDnsManager.enforceDefaultDns` → the local DNS VPN starts

2. **~2 minutes after enrollment (background)** — the full app sweep runs
   (`AppBlocklist.enforceAllInstalled`) → everything matching the denylist is removed
   per [Layer 2](#layer-2-app-package-denylist).

3. **Continuously** — package installs trigger the same sweep (`PackageChangeReceiver`), hosts are
   refreshed daily, and the VPN self-heals and restarts on stale heartbeats.

---

## Layer 1 — system / device-owner restrictions

Applied immediately, at enrollment, via `UserManager.addUserRestriction`. Always on, not per-app:

| Restriction | What it does |
|---|---|
| `DISALLOW_INSTALL_UNKNOWN_SOURCES` | Only Play Store installs. Any third-party APK installer is refused, including self-update session confirmations unless briefly lifted. |
| `DISALLOW_SAFE_BOOT` | Safe boot mode disabled (no "keep it simple / no apps" fallback). |
| `DISALLOW_FACTORY_RESET` | Factory reset via system settings is disabled (you can still start it from the in-app countdown; it stays **you** driving it). |
| `DISALLOW_ADD_USER` | Extra user profiles can't be added. |
| `DISALLOW_CONFIG_PRIVATE_DNS` | You cannot change Private DNS settings (the filtering host is chosen by the app, not by you). |
| `DISALLOW_DEBUGGING_FEATURES` | USB debugging / developer options disabled. |

Plus: a **lock screen** is enforced — numeric PIN, minimum length 6 — at enrollment, so the
device can never boot unattended without a PIN. (This also triggers full-device encryption on
Android 10+.)

## Layer 2 — app package denylist (fresh install sweep)

The sweep runs ~2 minutes after provisioning and again on install events. Every installed
package is checked against a hard denylist (explicit packages + keyword/token match +
third-party browser detection).

For each match:

- **Non-system apps** → **uninstalled** (deleted from storage). Uninstalling is what makes
  the blocklist mean something — hiding an app only hides it. The removal is performed by
  `AppRemover` via `PackageInstaller.uninstall`:
  - if the platform refuses the uninstall (or the app survives it, e.g. an update-only
    removal), the package falls back to hiding it, and to suspending it if that also
    refuses — the same ladder, never an uninstall loop;
  - `PackageRemovalReceiver` reports the async uninstall result and drives that same fallback.
  - system packages are never sent to the uninstall path.
- **System packages** → suspended only (hiding a system package silently removes features
  that depend on it — e.g. gesture navigation — and deleting one is impossible anyway, so
  that never happens).
- **Chrome** → hidden only, explicitly never suspended or uninstalled (it's the Android
  System WebView provider; suspending or removing it would break WebView in every app).
- **Protected packages** → never touched — see below.
- **Allowlisted packages** → actively un-suspended and un-hidden even if previously blocked —
  see below.
- The default **HOME screen** package is never blocked, regardless of what the list says.

### What the denylist blocks — and by what rule

| Category | Apps blocked (representative package names) |
|---|---|
| Short-form video & visual social media | YouTube family, TikTok/Douyin/Musically/Triller/Likee/Bigo, Instagram/Threads, Facebook, Snapchat, RedNote/Xiaohongshu, Pinterest, BeReal, Locket, Lapse, Triller, Newsflapper-video, Upscrolled, Kuaishou, RecTwo (roposo), Firework, Fanbase, VSCO, Imgur, 9GAG, Ifunny, AzarLive, LiveU |
| Short-form drama / cliffhanger | NewLeaf, Storymatrix, Shorttv, Goodshort, Netshort, DramaWave, PocketFM |
| Live streaming & binge video | Twitch, Kick, BigoLive, Sgiggle, Trovo, Netflix, Disney+, Hulu, HBO/WB (hbomax), Amazon (avod), Peacock, CBS, Crunchyroll, Tutub, Pluto TV, Plex, Viki |
| News & visual card aggregators | Google Magazines/News, Flipboard, SmartNews, NewsBreak, Yahoo News, Bing News, Ground News, inkl, Nis, Eterno, Newshunt, Yana |
| Chinese / ultra-cheap & gamified shops | Temu, Shein, AliExpress, Wish, Joom, Dhgate, BangGood, Shopee (regionals), Lazada, ShopCider |
| Dating & swipe discovery | Tinder, Hinge, Bumble, Grindr, Badoo, OkCupid, Hily, Feeld, Coffee Meets Bagel, Pure, Match, Her, Boo, Happn, Fruits, Taimi, Raya, Wizz, Yubo |
| Polymarket & sports-betting | Polymarket (keyword), DraftKings, Fanduel, Bet365, BetMGM, Caesars, Unibet |
| Mobile games (addictive/gacha/loop) | Genshin Impact, Wuthering Waves, NiKK, Blue Archive, Reverse:1999, Azur Lane, SnqxExilium, Ash Echoes, Fate/Grand Order, Arknights, com2us summoners war, RaidLegends, hgame, Roblox, Brawl Stars, Pokemon TCG, FIFA/FC24, Marvel Snap, Master Duel, DB Legends, Candy Crush, Royal Match, Homescapes, Gardenscapes, Toon Blast, Toy Blast, Merge Mansion, Travel Town, Block Blast, Monopoly Go, Coin Master, Slotomania, Clash of Clans/Clash Royale, Whiteout, Last War, Rise of Kingdoms, Evony, Hayday, Township, Pokemon Go, Monster Hunter Now, Fortnite, PUBG Mobile, Call of Duty, Free Fire (max), Story Gamer, Mobile Legends, Wild Rift, Fall Buddies, Subway Surfer, NYTimes Crossword/Wordle |
| AI companion apps | Character.AI, Replika, Nomi, Kindroid, Beauchamp, Weaver (prod), Polybuzz, Janitorai, Crushon, Paradot |
| Gamified learning & habit apps | Duolingo, Headway, Deepstash, Scrolled, Blinkist, Shortform, Curio, Nibble, Language Drops, Babbel, Busuu, Memrise, Mimo, Brilliant, Kahoot, Quizlet, Yousician, Wonder, Lumosity, Peak Brain, Impulse, Finch, Habitica, Strava, SweatCoin |
| Tor Browser | Orbot/Tor Browser (`org.torproject.torbrowser`, `org.torproject.torbrowser_alpha`, `com.ornet.torbrowser`) |

The denylist is also applied by **package-name keywords** (`tiktok`, `facebook`, `twitch`,
`netflix`, `genshin`, `polymarket`, `roulette`-like betting brands, and ~150 similar tokens)
— so packages not listed above are still blocked if their package name or description
matches.

### Always allowed (never blocked, even if matched)

WhatsApp (both `com.whatsapp` and `com.whatsapp.w4b`), Telegram, Signal (securesms), Google
Maps, Google GMail (GM), the Play Store (`com.android.vending`), Google Messages, Spotify,
Chrome. (Chrome is allowed to **stay installed but is hidden** so it can't be used as a
browser — see below.) The Morphe-patched Messenger build (renamed package — see
`DnsConfig.MANAGED_MESSENGER_PACKAGE`) is also allowlisted: it is never blocked or
uninstalled. The official Messenger package (`com.facebook.orca`) stays blocked.

Installing the managed Messenger build (a Morphe-patched build repackaged under
`DnsConfig.MANAGED_MESSENGER_PACKAGE`) is additionally gated: the install is only allowed
after an explicit operator attestation that the build contains the feed removal, and
unverified/checksum-less installs are refused. de-goop never hosts or distributes the
official Messenger APK — it guides you through obtain → patch → serve, like Morphe does.

### Protected (never blocked, never touched)

System UI, launchers (Nexus, Samsung One UI, other), Settings, Play Store, setup wizards
(all OEM), provisioning/partnersetup components, Play services (GMS) and GSF, the default
HOME screen.

---

## Layer 3 — Chrome URLBlocklist (Web)

Applied at enrollment and on every worker sweep. Chrome's URLBlocklist (a device-owner managed
policy) blocks the following domains on the **web** (both HTTP and HTTPS, all subdomains):

`youtube.com`, `youtu.be`, `netflix.com`, `douyin.com`, `tiktok.com`, `instagram.com`,
`facebook.com`, `reddit.com`, `snapchat.com`, `pinterest.com`, `tumblr.com`, `linkedin.com`,
`twitch.tv`, `x.com`, `twitter.com`, `weibo.com`, `zhihu.com`, `xiaohongshu.com`,
`bilibili.com`, `douban.com`, `quora.com`, `medium.com`, `9gag.com`, `dailymotion.com`,
`deviantart.com`, `flickr.com`, `buzzfeed.com`, `imgur.com`, `vimeo.com`, `threads.net`,
`bsky.app`

… plus anything the user adds under **My blocks → websites**.

Chrome is additionally restricted by managed policy:

- **SafeSearch** forced on (`ForceGoogleSafeSearch`).
- **YouTube restricted mode** forced on (`ForceYouTubeRestrict` = 2).
- **NTP suggestions** off, **notifications** off.
- **Chrome's own DNS resolver** disabled (`DnsOverHttpsMode=off`, `BuiltInDnsClientEnabled=false`)
  so Chrome queries go through the Android resolver → the local DNS VPN.

Chrome itself is never suspended/uninstalled — it is hidden as a browser. The WebView provider in
Chrome stays functional so apps can still render web content.

## Layer 4 — local DNS VPN (outbound traffic)

The core blocking layer. Android 12+ always-on local DNS VPN — a userspace relay that **never
replaces TCP**, only DNS resolution.

**What it is**

- A `VpnService` establishes a scoped tun (`192.0.2.1`), `/32` routes/DNS entries per upstream
  alias, and a default route into the tun (so apps that bind to VPNs have a destination).
- The blocking loop lives in a Rust core (`degoop-dns`). It takes DNS queries that arrive over the
  tunnel, matches them against the **current hosts list**, and relays all other traffic out to the
  physical network through protected sockets.
- A notification stays visible: "de-goop DNS filter active — Signal/WhatsApp allowed".
- A 15-minute `DnsFailoverWorker` reads a heartbeat file; a stale tunnel is force-restarted.

**What gets blocked (DNS-level)**

| What | How |
|---|---|
| **Steven Black alternate hosts list** — `fakenews-gambling-porn-social` (the full alternate hosts file). Includes ads and tracker domains plus the social/gambling/porn/fakenews categories. Refreshed daily by `HostsSyncWorker`; never bundled. | Every domain in this file fails to resolve. |
| **Static extra domains** — tracker/telemetry/ad domains missing from the hosts list (FreshWorks, Bugsnag, Sentry, TikTok log, Yahoo UDC/log.fc, Yandex AppMetrica, Xiaomi mistat, Huawei hicloud, Apple `api-adservices.apple.com`, Samsung health analytics). | Same. |
| **DoH provider canaries** — `dns.google`, `cloudflare-dns.com`, `dns.quad9.net`, `dns.nextdns.io`, `doh.opendns.com`, `doh.cleanbrowsing.org`, `use-application-dns.net`, … | NXDOMAIN — keeps apps on the local filtered resolver instead of bypassing it. |

**What stays allowed (whitelist — suffix match)**

WhatsApp (`whatsapp.com`, `whatsapp.net`) and Signal (`signal.org`, `signal.art`, `signal.group`,
`signal.link`, `signal.me`, `signal.tube`, `signalmessenger.org`, `signalmessenger.com`).

This is needed because Steven Black's `social` list blocks all of `whatsapp.*` — the
whitelist overrides the hosts list regardless of what it says.

**Exclusions**

Android Auto (`gearhead`), Play services, GSF, and the Morphe-patched Messenger build are
explicitly **outside** the VPN (gearhead shares the com.google.uid.shared UID and carries
AA transport/setup; a tunnel breaks AA). The patched Messenger is excluded the same way — it
must reach Meta's backend, which the local filter blocks; the patch itself (no feed button)
happens offline and is not something a network layer can selectively filter out.

**What this layer does NOT do**

- It does not filter anything other than DNS. Social apps whose endpoints are whitelisted or
  on the local subnet still work.
- It does not block traffic to unblocked IPs.
- It does not filter page content inside Chrome (that's Layer 3's job).
- It cannot block data fully online-only apps unless their host fails to resolve.

## Layer 5 — F-Droid search / install / update moderation

When you search, install or update apps via the F-Droid tab, results are filtered by the
built-in moderation policy (keyword, package-name and metadata checks — the same logic that
decides what the daily sweep would block):

- social/video/media-distraction packages (hard-coded package tokens — YouTube/TikTok/Instagram/
  Netflix/Reddit/…),
- apps whose name/summary mentions social/video/dating/gambling/etc.,
- F-Droid categories like "social network", "online media player", "multimedia" when
  accompanied by video/social/stream/chat/fediverse signals,
- video/social frontends and fediverse clients.

Blocked results are hidden at search time (not silently — the surviving count tells you).
Install/update attempts on any result still match the blocker and are refused with an error
toast.

## Layer 6 — user overrides (My blocks / watched / websites)

Anything you add under **My blocks** — blocked packages, watched packages (usage prompt) and
blocked domains — is enforced immediately and also included in Layer 2/3/4 as applicable:

- Blocked packages → uninstalled (deleted from storage), like any other denylist hit.
- Watched packages → unlimited-blocking is disabled but a confirmation prompt fires after
  30 minutes of continuous screen time (a system notification with **Block now** / **Keep**).
- Blocked websites → added to the Chrome URLBlocklist (Layer 3).
- Imports are strictly **additive** — nothing removed.

---

## What is NOT blocked on a fresh install

| Thing | Why |
|---|---|
| WhatsApp, Telegram, Signal, Gmail/GM, Google Maps, Messages, Spotify | In the allowlist. |
| System UI, launchers, Settings, Play Store, setup wizards, GMS | Protected — never suspended, never touched. |
| Chrome (as the WebView provider) | Hidden as a browser, but the WebView core stays alive. |
| Android Auto (gearhead), Play services, GSF | Excluded from the VPN so Auto and provisioning stay alive. |
| Your existing home screen | Never blocked, regardless of what else matches. |
| Normal traffic (apps, music, chats, file sync) that is not on the hosts list | The VPN relays TCP out normally. |

---

## Quick reference

Fresh install → **enrollment time** (restrictions, PIN, Chrome policy, DNS VPN) → **~2 min**
(app sweep) → **daily** (hosts refresh) → **every 15 min** (stale-tunnel check).

Blocking is **DNS + package policy + Chrome policy + F-Droid moderation + user overrides**.
Non-system blocked apps are **deleted from storage** — that is the one irreversible step.
System apps are suspended (reversible) and Chrome is hidden (reversible), everything else is
filtered or metadata-only, and allowlist remediation actively un-suspends and un-hides.
