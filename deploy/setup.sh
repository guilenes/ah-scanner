#!/usr/bin/env bash
# Run on the server, from ~/ah-scanner:  bash deploy/setup.sh
set -euo pipefail
cd "$(dirname "$0")/.."

echo "== Installing Java 21 and Maven"
sudo apt-get update -y
sudo apt-get install -y openjdk-21-jdk-headless maven

echo "== Building"
mvn -q -B package

echo "== Server config: no addon export (the game is on your PC, not here)"
sed -i 's/^addon\.data\.path=.*/addon.data.path=/' config.properties

echo "== Installing the service (starts now and after every reboot)"
sudo cp deploy/ah-scanner.service /etc/systemd/system/ah-scanner.service
sudo systemctl daemon-reload
sudo systemctl enable --now ah-scanner

echo "== Done. Live log: journalctl -u ah-scanner -f"
