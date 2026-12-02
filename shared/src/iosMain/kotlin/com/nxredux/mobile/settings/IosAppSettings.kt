package com.nxredux.mobile.settings

import com.nxredux.mobile.achievements.RaSortOrder
import com.nxredux.mobile.runner.ContentRef
import com.nxredux.mobile.storage.IosStoragePaths
import platform.Foundation.NSUserDefaults
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/**
 * iOS [AppSettings] backed by [NSUserDefaults.standardUserDefaults], including [cloudServerUrl] persistence
 * and defaulting [treeRef] to `Documents/NXRedux`.
 */
class IosAppSettings(
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
) : AppSettings {

    private fun bool(key: String, default: Boolean): ReadWriteProperty<Any?, Boolean> =
        object : ReadWriteProperty<Any?, Boolean> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): Boolean =
                if (defaults.objectForKey(key) == null) default else defaults.boolForKey(key)

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) {
                defaults.setBool(value, forKey = key)
            }
        }

    private fun int(key: String, default: Int): ReadWriteProperty<Any?, Int> =
        object : ReadWriteProperty<Any?, Int> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): Int =
                if (defaults.objectForKey(key) == null) default else defaults.integerForKey(key).toInt()

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: Int) {
                defaults.setInteger(value.toLong(), forKey = key)
            }
        }

    private fun str(key: String, default: String = ""): ReadWriteProperty<Any?, String> =
        object : ReadWriteProperty<Any?, String> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): String =
                defaults.stringForKey(key) ?: default

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) {
                defaults.setObject(value, forKey = key)
            }
        }

    private fun nullableStr(key: String): ReadWriteProperty<Any?, String?> =
        object : ReadWriteProperty<Any?, String?> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): String? =
                defaults.stringForKey(key)

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: String?) {
                if (value == null) defaults.removeObjectForKey(key) else defaults.setObject(value, forKey = key)
            }
        }

    private fun lines(key: String): ReadWriteProperty<Any?, List<String>> =
        object : ReadWriteProperty<Any?, List<String>> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): List<String> =
                (defaults.stringForKey(key) ?: "").lineSequence().filter { it.isNotBlank() }.toList()

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: List<String>) {
                defaults.setObject(value.joinToString("\n"), forKey = key)
            }
        }

    private inline fun <reified E : Enum<E>> enumProp(key: String, default: E): ReadWriteProperty<Any?, E> =
        object : ReadWriteProperty<Any?, E> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): E {
                val raw = defaults.stringForKey(key) ?: return default
                return enumValues<E>().firstOrNull { it.name == raw } ?: default
            }

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: E) {
                defaults.setObject(value.name, forKey = key)
            }
        }

    override var treeRef: ContentRef?
        get() = defaults.stringForKey("nx.tree_ref")?.let(::ContentRef) ?: IosStoragePaths.homeRef()
        set(value) {
            if (value == null) defaults.removeObjectForKey("nx.tree_ref")
            else defaults.setObject(value.value, forKey = "nx.tree_ref")
        }

    override var extraFolders: List<ExtraFolder>
        get() = (defaults.stringForKey("nx.extra_folders") ?: "").lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val idx = line.indexOf('\t')
                if (idx > 0) ExtraFolder(line.substring(0, idx), ContentRef(line.substring(idx + 1))) else null
            }
            .toList()
        set(value) {
            defaults.setObject(value.joinToString("\n") { "${it.id}\t${it.ref.value}" }, forKey = "nx.extra_folders")
        }

    override var defaultTags: Map<String, String>
        get() = (defaults.stringForKey("nx.default_tags") ?: "").lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val idx = line.indexOf('\t')
                if (idx > 0) line.substring(0, idx) to line.substring(idx + 1) else null
            }
            .toMap()
        set(value) {
            defaults.setObject(value.entries.joinToString("\n") { "${it.key}\t${it.value}" }, forKey = "nx.default_tags")
        }

    override var padSkin: Boolean by bool("nx.pad_skin", true)
    override var padTheme: PadTheme by enumProp("nx.pad_theme", PadTheme.DEFAULT)

    override var menuStyles: Map<MenuCategory, MenuStyle>
        get() = MenuStyles.decode(defaults.stringForKey("nx.menu_styles"))
        set(value) = defaults.setObject(MenuStyles.encode(value), forKey = "nx.menu_styles")

    override var gameListStyle: MenuStyle
        get() = defaults.stringForKey("nx.game_list_style")
            ?.let { raw -> MenuStyle.entries.firstOrNull { it.name == raw } }
            ?.takeIf { it in MenuStyles.GAME_LIST_STYLES }
            ?: MenuStyles.DEFAULT_GAME_LIST_STYLE
        set(value) = defaults.setObject(value.name, forKey = "nx.game_list_style")

    override var menuOrientations: Map<MenuCategory, MenuOrientation>
        get() = MenuStyles.decodeOrientations(defaults.stringForKey("nx.menu_orientations"))
        set(value) = defaults.setObject(MenuStyles.encodeOrientations(value), forKey = "nx.menu_orientations")

    override var gameListOrientation: MenuOrientation by enumProp("nx.game_list_orientation", MenuStyles.DEFAULT_ORIENTATION)
    override var gameListVerticalAlignment: VerticalListAlignment by enumProp("nx.game_list_vertical_alignment", VerticalListAlignment.DEFAULT)

    override var toolApps: List<String> by lines("nx.tool_apps")
    override var androidConsoleApps: List<String> by lines("nx.android_console_apps")
    override var androidGamesAsked: Boolean by bool("nx.android_games_asked", true)
    override var androidPins: List<String> by lines("nx.android_pins")

    override var raEnabled: Boolean by bool("nx.ra_enabled", false)
    override var raUsername: String by str("nx.ra_username")
    override var raToken: String? by nullableStr("nx.ra_token")
    override var raShowNotifications: Boolean by bool("nx.ra_show_notifications", true)
    override var raNotificationSeconds: Int by int("nx.ra_notification_seconds", 3)
    override var raProgressSeconds: Int by int("nx.ra_progress_seconds", 1)
    override var raSortOrder: RaSortOrder by enumProp("nx.ra_sort_order", RaSortOrder.DEFAULT)

    override var ssUsername: String by str("nx.ss_username")
    override var ssPassword: String? by nullableStr("nx.ss_password")
    override var sgdbApiKey: String? by nullableStr("nx.sgdb_api_key")
    override var tgdbApiKey: String? by nullableStr("nx.tgdb_api_key")
    override var artReplaceExisting: Boolean by bool("nx.art_replace_existing", false)

    override var showHomeTab: Boolean by bool("nx.show_home_tab", true)
    override var showConsolesTab: Boolean by bool("nx.show_consoles_tab", true)
    override var showCollectionsTab: Boolean by bool("nx.show_collections_tab", true)
    override var showToolsTab: Boolean by bool("nx.show_tools_tab", true)
    override var showNewShelf: Boolean by bool("nx.show_new_shelf", true)
    override var showNotStartedShelf: Boolean by bool("nx.show_not_started_shelf", true)
    override var showNetplayHint: Boolean by bool("nx.show_netplay_hint", true)

    override var consoleArt: ConsoleArt by enumProp("nx.console_art", ConsoleArt.DEFAULT)
    override var gameListArt: GameListArt by enumProp("nx.game_list_art", GameListArt.DEFAULT)
    override var backdropArt: BackdropArt by enumProp("nx.backdrop_art", BackdropArt.DEFAULT)

    override var menuPageTitle: Boolean by bool("nx.menu_page_title", MenuStyles.DEFAULT_PAGE_TITLE)
    override var menuButtonHints: Boolean by bool("nx.menu_button_hints", MenuStyles.DEFAULT_BUTTON_HINTS)
    override var menuExtraInfo: Boolean by bool("nx.menu_extra_info", MenuStyles.DEFAULT_EXTRA_INFO)
    override var menuHomeStats: Boolean by bool("nx.menu_home_stats", true)
    override var gameListLayoutOptions: Boolean by bool("nx.game_list_layout_options", true)
    override var gameListAchievementsPanel: Boolean by bool("nx.game_list_achievements_panel", true)

    override var padVibration: PadVibration by enumProp("nx.pad_vibration", PadVibration.DEFAULT)
    override var gameRumble: GameRumble by enumProp("nx.game_rumble", GameRumble.DEFAULT)
    override var accent: AccentPreset by enumProp("nx.accent", AccentPreset.DEFAULT)
    override var secondaryAccent: SecondaryAccent
        get() {
            val raw = defaults.stringForKey("nx.secondary_accent") ?: return SecondaryAccent.DEFAULT
            return SecondaryAccent.entries.firstOrNull { it.id == raw } ?: SecondaryAccent.DEFAULT
        }
        set(value) {
            defaults.setObject(value.id, forKey = "nx.secondary_accent")
        }

    override var cloudServerUrl: String by str("nx.cloud_server_url")
}
