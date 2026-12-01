package com.android.zdtd.service.io

/** Build the root-side publication step for an archive that has already been validated. */
internal fun publishImportedBackupCommand(sourcePath: String, directory: String, name: String): String {
  require(name.endsWith(".zdtb") && !name.startsWith('.') && '/' !in name && '\u0000' !in name)
  val script = """
    source=${shellQuote(sourcePath)}
    directory=${shellQuote(directory)}
    target=${shellQuote("$directory/$name")}
    staging=${shellQuote("$directory/.$name.partial")}
    part="${'$'}staging/archive"

    fail() { printf '%s\n' "${'$'}1" >&2; exit 1; }
    target_exists() { [ -e "${'$'}target" ] || [ -L "${'$'}target" ]; }

    mkdir -p "${'$'}directory" || exit 1
    if target_exists; then fail 'Backup with this name already exists'; fi
    umask 077
    # Reserve a staging path on the same filesystem before copying.
    mkdir "${'$'}staging" || exit 1
    trap 'rm -f "${'$'}part"; rmdir "${'$'}staging"' 0

    if ! cp "${'$'}source" "${'$'}part" 2>/dev/null && ! cat "${'$'}source" > "${'$'}part"; then
      fail 'Could not copy the validated backup'
    fi
    [ -s "${'$'}part" ] || fail 'Staged backup is empty'
    chmod 0644 "${'$'}part" 2>/dev/null || true
    if target_exists; then fail 'Backup with this name already exists'; fi
    mv -n "${'$'}part" "${'$'}target" || exit 1
    # Some mv implementations return zero even when -n skipped the move.
    if [ -e "${'$'}part" ] || [ ! -f "${'$'}target" ]; then fail 'Backup was not published'; fi
  """.trimIndent()
  // libsu takes command lines, not argv. Keep exit and traps in a single child shell.
  return "sh -c ${shellQuote(script)}"
}

private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
