#!/usr/bin/env bash
set -euo pipefail
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BIN_DIR="${HOME}/.local/bin"
APP_DIR="${HOME}/.local/share/applications"

mkdir -p "$BIN_DIR" "$APP_DIR"
chmod +x "$DIR/miratv-sender.py" "$DIR/cast.sh"
ln -sf "$DIR/miratv-sender.py" "$BIN_DIR/miratv-sender"

sed "s|@EXEC@|$BIN_DIR/miratv-sender|g" "$DIR/miratv-sender.desktop.in" > "$APP_DIR/miratv-sender.desktop"
echo "Installed CLI: $BIN_DIR/miratv-sender"
echo "Installed desktop launcher: $APP_DIR/miratv-sender.desktop"
