#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="/mnt/d/workspace/github_project/AlphaRsiX"

echo "==> 1/3 Checking Java 25, Maven, and Python 3.12"
if ! command -v java >/dev/null 2>&1 || ! java -version 2>&1 | grep -q 'version "25\.'; then
  sudo apt-get update
  sudo apt-get install -y curl wget gpg ca-certificates maven python3.12 python3.12-venv openssl
  wget -qO - https://packages.adoptium.net/artifactory/api/gpg/key/public | sudo gpg --dearmor --yes -o /usr/share/keyrings/adoptium.gpg
  echo "deb [signed-by=/usr/share/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb $(. /etc/os-release && echo "$VERSION_CODENAME") main" | sudo tee /etc/apt/sources.list.d/adoptium.list >/dev/null
  sudo apt-get update
  sudo apt-get install -y temurin-25-jdk
fi

if ! command -v mvn >/dev/null 2>&1; then
  sudo apt-get update && sudo apt-get install -y maven
fi

java -version
mvn -version

echo "==> 2/3 Running Java 25 full Maven verification"
cd "$REPO_ROOT"
mvn -B -ntp -f alpharsix/pom.xml verify

echo "==> 3/3 Running Python research contract check"
python3 alpharsix-research/tests/contracts/check_contracts.py

echo "==> All WSL2 backend & contract checks passed!"
