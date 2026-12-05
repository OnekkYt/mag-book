# Mag Book v2 (Fabric 26.2 + Paper 26.2 + Cloud Backend)

Automatically turns **MP4 videos**, **code files (PHP, Java, Python, etc.)**, **PDFs**, **manga archives (`.cbz` / `.zip`)**, **folders of images**, and **single images** into interactive Minecraft books!

> **Backwards Compatible:** Mag Book v2 seamlessly reads both new v2 books (`[Mag Book v2]`) and legacy v1 books (`[Mag Book]` / `[MangaBook]`).

## Features
- **MP4 Media Books (Video + Synchronized Audio)**:
  - Drag & drop any `.mp4` onto the Minecraft window to play video + audio inside a custom in-game player (`Play/Pause`, `Restart`, `Loop`, `Mute`, clickable seekbar).
  - **Upload size limits:** **20 MB** for normal players, **1 GB (1024 MB)** for VIP players.
  - Pre-configured VIP list (`lubieloki`, `AdamMickiewicz`, `Onekk_`, `Empik`, `bzimienny`, `Ertiii21`) + server-side management via **`/magbookvip add|remove|list <player>`** (Paper) or **`magbook-vip add|remove|list <player>`** (Cloud VPS).
- **In-Game Code Editor & Live PHP / HTML / JS Runner**:
  - Built-in multi-line **Code Editor** tab supporting **PHP** (default), **HTML**, **JavaScript**, Java, Python, CSS, SQL, JSON, C++, and Text — type, paste, or drag-and-drop source files directly onto Minecraft.
  - **Execute PHP, HTML/CSS & JS live inside books:** Click **Run** (or **Test Run** in the editor) to run sandboxed PHP (`<?php ... ?>`, `<?= ?>`, `mc_player()`, `mc_pos()`), interactive HTML/CSS (`<h1>`, cards, colors, `<style>`), and live JavaScript (`console.log`, `alert`, `document.getElementById`, clickable `<button onclick="...">`) with zero OS/file/network risk and infinite-loop protection.
  - Modded players open a dark IDE-style syntax-highlighted viewer with line numbers, **Run / View Code**, **Copy**, and **Edit Copy**.
  - **Players without the mod** can still read every line of code cleanly inside the vanilla Written Book (with parchment syntax coloring on Paper/Fabric servers).
- **Full-Resolution HD Book Reader** (Fabric 26.2 client mod, Java 25):
  - Single-page & Two-Page Book Spread layouts (`S`), RTL/LTR reading order (`R`), Parchment/Dark themes (`T`), zoom & pan.
  - Multi-book anti-spam cooldown (`2.6s`) to prevent `"Book edited too quickly!"` kicks, plus a dedicated **Cancel** button to stop any conversion, upload, or signing immediately.
  - Every generated book includes the official download link: `https://github.com/OnekkYt/mag-book`.
- **Survival-Friendly & Multiplayer Ready**:
  - Craft **Blank Mag Book** (`Book + Ink Sac + Paper`) and clone bound books in any crafting grid.
  - Works on **ANY server** via Cloud Backend + Book & Quill, OR with the optional **Paper 26.2 Companion Plugin** (`paper-plugin/`).

## Project Structure
- Root (`src/`, `build.gradle`): **Mag Book Fabric 26.2 Mod** (`mag-book-2.0.0.jar`, bundles Apache PDFBox 3.0.8)
- `paper-plugin/`: **MagBookPaper** companion plugin for Paper 26.2 (`mag-book-paper-2.0.0.jar`)
- `cloud-backend/`: Python 3 HTTP backend (`server.py`, `magbook-vip`) with `ffmpeg` MP4 transcoding & VIP enforcement

## Building
Requires **JDK 25**.

```bash
# Build Fabric 26.2 Mod
./gradlew build

# Build Paper 26.2 Plugin
cd paper-plugin
./gradlew build
```

## In-Game Commands
- Press **`M`** (or `/magbook` / `/mb`) — open Media/Books, Code Editor & Library
- `/magbook code` — open directly to the Code Editor
- `/magbook cancel` — cancel an active conversion/upload/signing job
- `/magbook create <path>` — convert a `.mp4`, `.pdf`, `.cbz`, `.zip`, folder, or image
- `/magbook import` — batch-import everything in `.minecraft/mangabook/import/`
- `/magbook library` — open your v2 Library
- `/magbook backend [url]` — view or change the Cloud Backend URL
- `/magbookvip <list|add|remove> [player]` *(Paper server OP)* — manage VIP MP4 players

## License
MIT
