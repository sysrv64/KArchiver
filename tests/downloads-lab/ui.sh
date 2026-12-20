#!/usr/bin/env sh
# SPDX-License-Identifier: GPL-3.0-only
set -eu
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
src="$here/../../app/src/downloadsLab19/java/dev/samy/downloads"
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT
javac --release 17 -d "$classes" \
    "$src/DownloadUiSession.java" "$src/PendingGrantReleases.java" \
    "$here/UiSessionTest.java" "$here/PendingGrantReleasesTest.java"
java -cp "$classes" dev.samy.downloads.UiSessionTest
java -cp "$classes" dev.samy.downloads.PendingGrantReleasesTest
