#!/bin/sh
# Downloads the headers and loader libraries of the Oculus Mobile SDK (VrApi 1.9) that this app is
# built against. They are copyright Oculus VR, LLC and under its SDK licence, so they are not in this
# repository. Every file is checked against vrapi.sha256.
set -eu
cd "$(dirname "$0")"
from=https://raw.githubusercontent.com/MortimerGoro/ovr-mobile-sys/8043a30088266ec66573a811e1c249df8a226cc7/VrApi
to=app/src/main/jni/vrapi
while read -r sum file; do
    case $file in
        Include/*) url=$from/$file ;;
        *) url=$from/Libs/Android/${file%/*}/Release/${file##*/} ;;
    esac
    mkdir -p "$to/$(dirname "$file")"
    curl -fsSL --retry 3 -o "$to/$file" "$url"
done < vrapi.sha256
if command -v sha256sum >/dev/null; then check="sha256sum -c"; else check="shasum -a 256 -c"; fi
list=$PWD/vrapi.sha256
(cd "$to" && $check "$list")
