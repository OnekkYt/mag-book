# MangaBook (Fabric 26.2 + Paper 26.2 + Cloud Backend)

Automatically converts **PDFs**, **manga archives (`.cbz` / `.zip`)**, **folders of images**, and **single images** into readable Minecraft books!

## Features
- **Full-Resolution HD Manga Reader** (Fabric 26.2 client mod, Java 25):
  - Single-page & Two-Page Book Spread layouts (`S`)
  - Right-to-Left (Manga) & Left-to-Right (Comic/Textbook) reading order (`R`)
  - Parchment Book & Dark Theater themes (`T`)
  - Zoom (`+` / `-` / `0` or `Ctrl + Scroll`) & click-drag panning
  - Natural alphanumeric chapter/page sorting (`page_2` before `page_10`)
  - Smart tall-strip (webtoon) gutter auto-splitting, optional 2-page scan splitting & margin trimming
  - Drag & drop `.pdf`, `.cbz`, `.zip`, folders, or images directly onto the Minecraft window!
- **Survival-Friendly**:
  - Craft **Blank Manga Book** (`Book + Ink Sac + Paper`) — consumed when binding books in Survival
  - Clone bound Manga Books in any crafting grid (`1 Manga Book + 1..8 Blank Manga Books`)
  - Native **Chiseled Bookshelf** storage (`#minecraft:bookshelf_books`)
- **Works on ANY Multiplayer Server**:
  1. **Zero-Plugin Mode (Cloud Backend + Vanilla Book & Quill):** Works on any Vanilla, Paper, Spigot, or Realms server without server plugins! Put a vanilla Book & Quill in your hotbar (`slots 1–9`), press `M`, and write — modded friends stream full HD pages from the Cloud Backend, while vanilla friends read Unicode Braille art pages!
  2. **Paper 26.2 Companion Plugin (`paper-plugin/`):** Adds server-side survival crafting/cloning, chunked HD syncing, and an automatic **Dynamic Bitmap-Font Resource Pack** so even 100% vanilla players see real crisp full-color PNG pages inside vanilla books!

## Project Structure
- Root (`src/`, `build.gradle`): **MangaBook Fabric 26.2 Mod** (bundles Apache PDFBox 3.0.8 via Jar-in-Jar)
- `paper-plugin/`: **MangaBookPaper** companion plugin for Paper 26.2
- `cloud-backend/`: Zero-dependency Python 3 HTTP backend (`server.py`) for plugin-free multiplayer sharing

## Building
Requires **JDK 25**.

```bash
# Build Fabric 26.2 Mod
./gradlew build

# Build Paper 26.2 Plugin
cd paper-plugin
./gradlew build
```

## In-Game Usage
- Press **`M`** (or run `/mangabook` / `/mb`) to open the Creator & Library screen.
- `/mangabook create <path>` — convert a `.pdf`, `.cbz`, `.zip`, folder, or image
- `/mangabook import` — batch-convert everything in `.minecraft/mangabook/import/`
- `/mangabook library` — open your Library
- `/mangabook backend [url]` — view or change the Cloud Backend URL

## License
MIT
