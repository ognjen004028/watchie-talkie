#!/usr/bin/env sh
set -eu

version='8.11.1'
expected_sha256='f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6'
cache_root="${HOME}/.gradle/watch-talkie"
gradle_home="${cache_root}/gradle-${version}"

if [ ! -x "${gradle_home}/bin/gradle" ]; then
    mkdir -p "${cache_root}"
    temp_dir=$(mktemp -d)
    trap 'rm -rf "${temp_dir}"' EXIT HUP INT TERM
    archive="${temp_dir}/gradle-${version}-bin.zip"
    url="https://services.gradle.org/distributions/gradle-${version}-bin.zip"

    if command -v curl >/dev/null 2>&1; then
        curl --fail --location --retry 3 --silent --show-error "$url" --output "$archive"
    elif command -v wget >/dev/null 2>&1; then
        wget --https-only --tries=3 --quiet "$url" --output-document="$archive"
    else
        echo 'Install curl or wget to download Gradle.' >&2
        exit 1
    fi

    if command -v sha256sum >/dev/null 2>&1; then
        actual_sha256=$(sha256sum "$archive" | awk '{print $1}')
    elif command -v shasum >/dev/null 2>&1; then
        actual_sha256=$(shasum -a 256 "$archive" | awk '{print $1}')
    else
        echo 'Install sha256sum or shasum to verify the Gradle download.' >&2
        exit 1
    fi
    if [ "$actual_sha256" != "$expected_sha256" ]; then
        echo "Gradle archive checksum mismatch: $actual_sha256" >&2
        exit 1
    fi

    if ! command -v unzip >/dev/null 2>&1; then
        echo 'Install unzip to extract Gradle.' >&2
        exit 1
    fi
    unzip -q "$archive" -d "$temp_dir"
    rm -rf "$gradle_home"
    mv "${temp_dir}/gradle-${version}" "$gradle_home"
fi

exec "${gradle_home}/bin/gradle" "$@"
