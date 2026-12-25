#!/bin/sh
# Version helpers for the Yaade server, for use from a pipeline or by hand.
#
# The product version lives in server/src/main/resources/version.properties as
# `version=A.B[.C.D]` - see that file for the numbering scheme.
#
# Commands:
#   version.sh get [FILE]         print the version from FILE (default: the
#                                 standard path; "-" reads stdin)
#   version.sh bump [FILE]        increment the last component in FILE, in
#                                 place, and print the new version
#   version.sh assert-gt OLD NEW  exit 0 if NEW > OLD, else exit 1
#
# `assert-gt` is aimed at a pipeline that treats a push to its deploy branch as a
# release: run it with the currently deployed version and the incoming one, and
# the build fails unless the version was bumped. It is just as usable by hand
# before opening a merge request.
#
# Comparison is integer-per-component across up to four parts, so 1.0.0.12 >
# 1.0.0.9 and 1.0.1.0 > 1.0.0.99 both hold - a string or decimal compare gets
# both of those wrong. Missing trailing components count as 0 ("1.0" == "1.0.0.0").
#
# POSIX sh on purpose: it has to run in minimal CI images that ship busybox and
# no other interpreter.

set -eu

DEFAULT_FILE="$(dirname "$0")/../server/src/main/resources/version.properties"

die() {
    echo "$@" >&2
    exit 1
}

# Pull the `version=` value out of a properties file (or stdin), ignoring
# comments, surrounding whitespace and any trailing content.
read_version() {
    _expr='s/^[[:space:]]*version[[:space:]]*=[[:space:]]*\([^[:space:]]*\).*/\1/p'
    if [ "$1" = "-" ]; then
        sed -n "$_expr"
    else
        [ -f "$1" ] || die "No such version file: $1"
        sed -n "$_expr" "$1"
    fi | head -n 1
}

validate() {
    echo "$2" | grep -Eq '^[0-9]+(\.[0-9]+){0,3}$' ||
        die "$1 version is not A.B[.C.D] with numeric parts: '$2'"
}

# Nth dot-separated component, defaulting to 0 when absent.
component() {
    _c=$(echo "$1" | cut -d. -f"$2")
    if [ -n "$_c" ]; then echo "$_c"; else echo 0; fi
}

# Exit 0 when $1 > $2, comparing component by component as integers.
version_gt() {
    _i=1
    while [ "$_i" -le 4 ]; do
        _a=$(component "$1" "$_i")
        _b=$(component "$2" "$_i")
        if [ "$_a" -gt "$_b" ]; then
            return 0
        fi
        if [ "$_a" -lt "$_b" ]; then
            return 1
        fi
        _i=$((_i + 1))
    done
    # All four components equal, so not greater.
    return 1
}

cmd_get() {
    _file="${1:-$DEFAULT_FILE}"
    _version=$(read_version "$_file")
    [ -n "$_version" ] || die "No 'version=' entry found in $_file"
    echo "$_version"
}

# Increment the last component in place. Only the `version=` line is rewritten,
# so every comment in the file survives - which matters, because that file is
# where the numbering scheme is documented.
cmd_bump() {
    _file="${1:-$DEFAULT_FILE}"
    [ "$_file" = "-" ] && die "bump needs a real file, not stdin"
    [ -f "$_file" ] || die "No such version file: $_file"
    _old=$(cmd_get "$_file")
    validate "current" "$_old"
    _new="$(component "$_old" 1).$(component "$_old" 2).$(component "$_old" 3)"
    _new="$_new.$(( $(component "$_old" 4) + 1 ))"

    # Write via a temp file rather than `sed -i`: the in-place flag is a GNU/BSD
    # incompatibility and busybox sed in the CI image is a third dialect.
    _tmp="$_file.bump.$$"
    if sed "s/^\([[:space:]]*version[[:space:]]*=[[:space:]]*\).*/\1$_new/" \
        "$_file" > "$_tmp"; then
        mv "$_tmp" "$_file" || die "Could not replace $_file"
    else
        rm -f "$_tmp"
        die "Could not rewrite $_file"
    fi
    echo "$_new"
}

cmd_assert_gt() {
    [ $# -eq 2 ] || die "usage: version.sh assert-gt OLD NEW"
    validate "old" "$1"
    validate "new" "$2"
    if version_gt "$2" "$1"; then
        echo "OK: $2 > $1"
    else
        die "Version not increased: '$2' is not greater than '$1'." \
            "Bump version= in server/src/main/resources/version.properties."
    fi
}

case "${1:-}" in
    get)
        shift
        cmd_get "$@"
        ;;
    bump)
        shift
        cmd_bump "$@"
        ;;
    assert-gt)
        shift
        cmd_assert_gt "$@"
        ;;
    *)
        die "usage: version.sh get [FILE|-] | version.sh bump [FILE] |" \
            "version.sh assert-gt OLD NEW"
        ;;
esac
