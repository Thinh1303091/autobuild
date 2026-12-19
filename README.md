# AutoBuild (Meteor addon, Minecraft 1.21.11)

## Build with GitHub (no Java needed on your PC)
1. Create a repository on github.com (private is fine) and push this folder to it:
     git init
     git add .
     git commit -m "AutoBuild"
     git branch -M main
     git remote add origin https://github.com/<your-name>/autobuild.git
     git push -u origin main
2. Open the repository > Actions tab > "Build AutoBuild". It starts on every push, or press "Run workflow".
   It downloads Litematica and MaLiLib from Modrinth by itself, so you do not need the `libs/` jars.
3. When the run is green, open it and download the "autobuild-mod" artifact (a zip). Inside is autobuild-0.1.0.jar.
   If the run is red, open the failed step and send the error lines.

## Build the mod (.jar) on your own PC
1. Install JDK 21 (for example Temurin 21) and make sure `java -version` shows 21.
2. Copy the Litematica and MaLiLib jars for 1.21.11 from your mods folder into `libs/`.
3. In this folder run:
   - Windows:     gradlew.bat build
   - Linux/macOS: ./gradlew build
   The first build downloads Minecraft, Yarn mappings and Meteor, so it takes a few minutes.
4. The mod is `build/libs/autobuild-0.1.0.jar`.
   (Ignore any `-sources` or `-dev` jar next to it.)

## Install
Put `autobuild-0.1.0.jar` in your `mods` folder next to: Fabric Loader, Meteor Client (1.21.11),
Litematica, MaLiLib, and SeaTech Easyplace if you use Easyplace mode. Open Meteor and find
the "Auto Build" category.

## Use
1. Load a schematic in Litematica and place it in the world.
2. Easyplace mode (default, setting "use-easyplace"): enable SeaTech Easyplace V2 with Direction: Auto,
   Rotation Spoofer and Litematica Smart Placement on. AutoBuild only picks where to place; Easyplace picks
   the item, the direction and handles sneaking.
   Standalone mode ("use-easyplace" off): turn Easyplace off; AutoBuild does item, direction and sneaking itself.
3. Enable "auto-build" and stand near the schematic.

## Auto Buy (settings group "Auto Buy", off by default)
- Turn on "auto-buy". When the block for the next placement is not in your inventory, the module runs
  /ah <item name>, clicks the matching stack, uses the next-page button if needed, then clicks confirm.
- Check against your server's windows before the first real use: confirm-slot (default 15),
  confirm-item-slot (default 13), next-page-column (default 5, the blue right arrow in the bottom row),
  auction-window-titles / confirm-window-titles.
- Safety: it only clicks a stack of the needed item, only confirms if the confirm window shows that item,
  and stops after max-purchases. max-price caps what you pay per listing (read from "Price: $800").
- Not found: it checks up to max-pages (default 10) pages, then gives up on that item for
  skip-item-seconds (default 300) and buys the next missing item.

## Auto Walk (settings group "Auto Walk", off by default)
- Needs Baritone (Meteor uses it as its path manager). Without it nothing moves.
- When nothing is in reach, it searches up to search-radius blocks for the lowest, nearest spot that still
  needs a block, touches an existing block, and uses a block you have (or can buy), then walks there.
  As soon as something is placeable it stops walking and places.

## If the build fails
Send the error lines. Most likely they are small method-name differences in the 1.21.11 mappings.
