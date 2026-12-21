# GlassWatch

Client-side Fabric mod for Minecraft 26.4. When you open `/orders` yourself, it reads the glass
orders on screen and pops a toast if the best price went up since the last time it saw it.

It is passive: it never sends commands, never clicks, never opens menus for you.

## Build

You need JDK 25 and Gradle 9.8 (or just open this folder in IntelliJ IDEA, which sets Gradle up for you).

    gradle build

The jar ends up in `build/libs/glasswatch-1.0.0.jar`. Drop it in your `mods` folder with Fabric API.

## Refresh key

Press **[** (rebind it in Options > Controls > Miscellaneous, "Refresh /order glass") to run `/order glass`.
From the world it runs in the background: the menu is never shown, the prices are read, and it closes again.
With the orders menu already open it just refreshes it. At most once per second.
Turn background mode off/on with `/glasswatch background`.

## Auto-refresh

`/glasswatch auto` turns on a timer that runs the same hidden `/order glass` check every 30 seconds
(`/glasswatch auto <seconds>` changes it, minimum 10). It only fires while you are in the world with no menu
or chat open, and it turns itself off if the command stops opening a menu. The setting is remembered.
Check your server's rules on automation first.

## Commands

- `/glasswatch debug`  then open `/orders`: prints the screen title and the raw lore of a glass entry, so you can check the parser.
- `/glasswatch price`  shows the last saved price.
- `/glasswatch reset`  clears the saved price.

## If it doesn't trigger

1. Run `/glasswatch debug` and open the orders screen.
2. If the title doesn't match, change `TITLE_KEYWORD` in `GlassWatchClient.java`.
3. If `parsedPrice` is wrong (e.g. it grabbed a total instead of a per-item price), adjust `parsePrice`.

## Other Minecraft versions

Edit `gradle.properties` (versions at https://fabricmc.net/develop) and the `depends` block in
`src/main/resources/fabric.mod.json`. For 1.21.11 or older, the Loom plugin id and dependencies differ
(`net.fabricmc.fabric-loom-remap`, `mappings`, `modImplementation`).
