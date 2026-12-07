#!/bin/sh
set -eu

REPO="${JDEP_REPOSITORY:-FantasyDream/jdep}"
VERSION="${JDEP_VERSION:-}"
INSTALL_DIR="${JDEP_INSTALL_DIR:-$HOME/.local/bin}"

fail() {
	printf 'jdep installer: %s\n' "$*" >&2
	exit 1
}

os=$(uname -s)
arch=$(uname -m)

[ "$os" = "Darwin" ] || fail "prebuilt binaries currently support macOS only; download manually from https://github.com/$REPO/releases"
[ "$arch" = "arm64" ] || fail "the prebuilt macOS binary requires Apple Silicon (arm64); download manually from https://github.com/$REPO/releases"

command -v curl >/dev/null 2>&1 || fail "curl is required"
command -v shasum >/dev/null 2>&1 || fail "shasum is required"
command -v install >/dev/null 2>&1 || fail "install is required"

if [ -n "$VERSION" ]; then
	case "$VERSION" in
	v*) tag="$VERSION" ;;
	*) tag="v$VERSION" ;;
	esac
else
	latest_url=$(curl -fsSL -o /dev/null -w '%{url_effective}' "https://github.com/$REPO/releases/latest") ||
		fail "could not resolve the latest GitHub Release"
	tag=${latest_url##*/}
	case "$tag" in
	v*) ;;
	*) fail "could not determine the latest release version from $latest_url" ;;
	esac
fi

version=${tag#v}
asset="jdep-$version-macos-arm64"
base_url="https://github.com/$REPO/releases/download/$tag"
tmp_dir=$(mktemp -d "${TMPDIR:-/tmp}/jdep-install.XXXXXX")

cleanup() {
	rm -rf "$tmp_dir"
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

printf 'Downloading jdep %s...\n' "$version"
curl -fsSL "$base_url/$asset" -o "$tmp_dir/$asset" ||
	fail "could not download $asset"
curl -fsSL "$base_url/SHA256SUMS" -o "$tmp_dir/SHA256SUMS" ||
	fail "could not download SHA256SUMS"

checksum_line=$(awk -v name="$asset" '{ sub(/\r$/, ""); if ($2 == name) { print; exit } }' "$tmp_dir/SHA256SUMS")
[ -n "$checksum_line" ] || fail "SHA256SUMS does not contain $asset"
printf '%s\n' "$checksum_line" | (cd "$tmp_dir" && shasum -a 256 -c -) ||
	fail "checksum verification failed"

mkdir -p "$INSTALL_DIR" || fail "could not create $INSTALL_DIR"
install -m 755 "$tmp_dir/$asset" "$INSTALL_DIR/jdep" ||
	fail "could not install to $INSTALL_DIR/jdep"

printf 'Installed jdep %s to %s/jdep\n' "$version" "$INSTALL_DIR"
case ":$PATH:" in
*":$INSTALL_DIR:"*) ;;
*)
	printf '\n%s is not on PATH. Add this to your shell profile:\n' "$INSTALL_DIR"
	printf '  export PATH="%s:%s"\n' "$INSTALL_DIR" "\$PATH"
	;;
esac

"$INSTALL_DIR/jdep" --version
printf '\nNext: run jdep setup to enable Maven auto-sync.\n'
