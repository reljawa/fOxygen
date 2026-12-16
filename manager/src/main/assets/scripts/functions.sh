#!/system/bin/sh

AX_SYSTEM_DIRS="${AX_SYSTEM_DIRS:-/system/bin /system/xbin /vendor/bin}"

# Resolve the phone's own copy of a tool (not BusyBox) into AX_TOOL_PATH.
ax_system_tool() {
  local name="$1" dir target
  AX_TOOL_PATH=
  for dir in $AX_SYSTEM_DIRS; do
    [ -x "$dir/$name" ] || continue
    if [ -L "$dir/$name" ]; then
      target=$(command readlink -f "$dir/$name" 2>/dev/null)
      case "$target" in
        */busybox*) continue ;;
      esac
    fi
    AX_TOOL_PATH="$dir/$name"
    return 0
  done
  return 1
}

# Dispatch each discovered BusyBox applet to the native Android binary first,
# then to BusyBox only when Android does not provide that tool.
ax_dispatch() {
  local name="$1"
  shift
  if ax_system_tool "$name"; then
    "$AX_TOOL_PATH" "$@"
    return $?
  fi
  if [ -n "$AX_BUSYBOX_CMD" ]; then
    "$AX_BUSYBOX_CMD" "$name" "$@"
    return $?
  fi
  echo "ax: command not found: $name" >&2
  return 127
}

# Discover applets at runtime; no hard-coded applet inventory is needed.
# Wrappers are created only for valid shell function names. Shell builtins are
# left untouched, and each wrapper performs native-first resolution at runtime.
ax_prefer_system_tools() {
  local list name bb
  AX_BUSYBOX_CMD=
  unset ASH_STANDALONE
  (set +o standalone) 2>/dev/null && set +o standalone

  list=
  for bb in "${AXERONLIB:+$AXERONLIB/libbusybox.so}" "$(command -v busybox 2>/dev/null)"; do
    [ -n "$bb" ] || continue
    [ -x "$bb" ] || continue
    list=$("$bb" --list 2>/dev/null) || list=
    if [ -n "$list" ]; then
      AX_BUSYBOX_CMD="$bb"
      break
    fi
  done

  [ -n "$list" ] || return 1

  for name in $list; do
    case "$name" in
      # Preserve shell builtins rather than shadowing their semantics.
      '['|'[['|echo|printf|test|true|false|kill|pwd|time|ulimit|cd|exec|eval|command|type|umask|wait|read|set|unset|exit|export|alias|unalias|trap|shift|return|break|continue|local) continue ;;
      ''|*[!A-Za-z0-9_]*) continue ;;
    esac
    eval "$name() { ax_dispatch '$name' \"\$@\"; }"
  done
}

ax_prefer_system_tools

ui_print() {
  echo "$1"
}

abort() {
  ui_print "$1"
  exit 1
}

print_title() {
  local len line1len line2len bar
  line1len=$(echo -n "$1" | wc -c)
  line2len=$(echo -n "$2" | wc -c)
  len=$line2len
  [ "$line1len" -gt "$line2len" ] && len=$line1len
  len=$((len + 2))
  bar=$(printf "%${len}s" | tr ' ' '*')
  ui_print "$bar"
  ui_print " $1 "
  [ "$2" ] && ui_print " $2 "
  ui_print "$bar"
}


grep_prop() {
  local REGEX="s/^$1=//p"
  shift
  local FILES=$@
  [ -z "$FILES" ] && FILES='/system/build.prop'
  cat "$FILES" 2>/dev/null | dos2unix | sed -n "$REGEX" | head -n 1
}

grep_get_prop() {
  result=$(grep_prop "$@")
  if [ -z "$result" ]; then
    # Fallback to getprop
    getprop "$1"
  else
    echo "$result"
  fi
}

#PLUGIN_INSTALLER

api_level_arch_detect() {
  API=$(getprop ro.build.version.sdk)
  ABI=$(getprop ro.product.cpu.abi)
  [ -n "$API" ] || API=$(grep_get_prop ro.build.version.sdk)
  [ -n "$ABI" ] || ABI=$(grep_get_prop ro.product.cpu.abi)
  if [ "$ABI" = "arm64-v8a" ]; then
    ARCH=arm64
    ABI32=armeabi-v7a
    IS64BIT=true
  elif [ "$ABI" = "x86_64" ]; then
    ARCH=x64
    ABI32=x86
    IS64BIT=true
  elif [ "$ABI" = "armeabi-v7a" ]; then
    ARCH=arm
    ABI32=armeabi-v7a
    IS64BIT=false
  elif [ "$ABI" = "x86" ]; then
    ARCH=x86
    ABI32=x86
    IS64BIT=false
  elif [ "$ABI" = "riscv64" ]; then
    ARCH=riscv64
    ABI32=riscv32
    IS64BIT=true
  fi
}

set_perm() {
  chown "$2":"$3" "$1" || return 1
  chmod "$4" "$1" || return 1
}

# $1 = MODPATH
set_perm_recursive() {
  # A custom script may request different directory and file modes.
  # Batch operations also preserve embedded spaces and newlines.
  [ -d "$1" ] && [ ! -L "$1" ] || return 1
  find "$1" \( -type f -o -type d \) -exec chown "$2:$3" {} + &&
    find "$1" -type f -exec chmod "$5" {} + &&
    find "$1" -depth -type d -exec chmod "$4" {} +
}

reset_manager() {
  local debug=$1

  print_title "Resetting AxManager"
  ui_print
  ui_print "$AXERONDIR"
  ui_print "- Removing plugins"

  for plugin in "$AXERONDIR"/plugins/*; do
      [ -d "$plugin" ] || continue

      echo "- Mark to remove $plugin"
      touch "$plugin/remove"
  done

  if [ -x "${AXERONLIB}/libaxeron.so" ]; then
    # Native igniter (built into libaxeron.so); the dex below is the fallback.
    "${AXERONLIB}/libaxeron.so" --igniter "$debug"
  else
    if [ -f "${AXERONLIB}/libaxreignite.so" ]; then
      export CLASSPATH="${AXERONLIB}/libaxreignite.so";
    else
      export CLASSPATH="${AXERONBIN}/ax_reignite.dex";
    fi
    app_process / frb.axeron.reignite.Igniter "$debug"
  fi

  rm -rf "$AXERONDIR"

  ui_print "Complete"
}

uninstall_axmanager() {
  local debug=$1
  local package=$2

  print_title "Uninstalling AxManager"
  ui_print

  for plugin in "$AXERONDIR"/plugins/*; do
      [ -d "$plugin" ] || continue

      echo "- Mark to remove $plugin"
      touch "$plugin/remove"
  done

  if [ -x "${AXERONLIB}/libaxeron.so" ]; then
    # Native igniter (built into libaxeron.so); the dex below is the fallback.
    "${AXERONLIB}/libaxeron.so" --igniter "$debug"
  else
    if [ -f "${AXERONLIB}/libaxreignite.so" ]; then
      export CLASSPATH="${AXERONLIB}/libaxreignite.so";
    else
      export CLASSPATH="${AXERONBIN}/ax_reignite.dex";
    fi
    app_process / frb.axeron.reignite.Igniter "$debug"
  fi

  rm -rf "$AXERONDIR"

  echo "GoodBye :)"

  sleep 3

  pm uninstall "$package"
  pkill -f axeron_server
}

# Use the APK's BusyBox unzip for consistent -x handling on different Android
# releases. Keep normal tool dispatch for scripts supplied by the plugin.
ax_unzip() {
  if [ -n "$AX_BUSYBOX_CMD" ]; then
    "$AX_BUSYBOX_CMD" unzip "$@"
  else
    unzip "$@"
  fi
}

ax_install_permissions() {
  if [ "$AX_INSTALL_PERMS" = 1 ] && [ -x "$AXERONLIB/libaxeron.so" ]; then
    (cd "$1" && "$AXERONLIB/libaxeron.so" --install-perms)
    local status=$?
    case "$status" in
      0) return 0 ;;
      126|127) ;; # binary unavailable on this system
      *) return "$status" ;;
    esac
  fi
  # Older servers have no native installer. Batch ordinary paths, exclude
  # links, and keep whitespace/newlines intact without a read loop.
  find "$1" \( -type f -o -type d \) -exec chown 2000:2000 {} + &&
    find "$1" \( -type f -o -type d \) -exec chmod 0755 {} +
}

# Only these managed directories participate in rollback. The script can
# of course make its own changes outside MODPATH.
ax_install_cleanup() {
  cd / || return 1
  if [ "$ax_committed" != 1 ]; then
    [ "$ax_new_flags" = 1 ] && rm -rf "$ax_flags"
    [ "$ax_new_plugin" = 1 ] && rm -rf "$ax_target"
    if [ -d "$ax_work/old" ]; then
      mv "$ax_work/old" "$ax_target" || { ui_print "! Backup: $ax_work/old"; return 1; }
    fi
    if [ -d "$ax_work/old_flags" ]; then
      mv "$ax_work/old_flags" "$ax_flags" || { ui_print "! Backup: $ax_work/old_flags"; return 1; }
    fi
  fi
  rm -rf "$ax_work"
}

install_plugin() {
  local AUTO_ENABLE=$1
  # The API appends 'exit 0' after this call. Fail with exit, never return
  # early on a failed extraction or we would report a successful install.
  case "$AXERONDIR" in
    /?*) ;;
    *) ui_print "! Invalid AXERONDIR"; exit 1 ;;
  esac
  [ -f "$ZIPFILE" ] || { ui_print "! Missing ZIP"; exit 1; }
  ax_committed=0
  ax_new_plugin=0
  ax_new_flags=0
  ax_work=$(mktemp -d "$AXERONDIR/.install.XXXXXXXX") || exit 1
  # Only the parent owns rollback. Preserve the failure code for the UI,
  # and treat an unexpected parent exit before commit as a failure.
  trap 'ax_rc=$?; ax_install_cleanup; [ "$ax_rc" -ne 0 ] || ax_rc=1; exit "$ax_rc"' EXIT
  trap 'exit 1' HUP INT TERM
  TMPDIR="$ax_work/tmp"
  local stage="$ax_work/new" cr line
  mkdir -p "$TMPDIR" "$stage" || abort "! Cannot create staging directory"
  cd "$TMPDIR" || abort "! Cannot enter staging directory"

  TMPPROP=$TMPDIR/module.prop
  # Some unzip implementations report a missing optional customize.sh as 11.
  ax_unzip -oq "$ZIPFILE" module.prop customize.sh -d "$TMPDIR" 2>"$TMPDIR/unzip.log" ||
    [ "$?" = 11 ] || { cat "$TMPDIR/unzip.log" >&2; abort "! Invalid plugin ZIP"; }
  [ -f "$TMPPROP" ] && [ ! -L "$TMPPROP" ] || abort "! Missing module.prop"
  [ ! -L "$TMPDIR/customize.sh" ] || abort "! Invalid customize.sh"

  MODID= MODNAME= MODAUTH= MODPLUGIN=
  cr=$(printf '\r')
  while IFS= read -r line || [ -n "$line" ]; do
    line=${line%"$cr"}
    case "$line" in
      id=*) MODID=${line#*=} ;;
      name=*) MODNAME=${line#*=} ;;
      author=*) MODAUTH=${line#*=} ;;
      axeronPlugin=*) MODPLUGIN=${line#*=} ;;
    esac
  done < "$TMPPROP"
  case "$MODID" in
    ''|[!a-zA-Z]*|*[!a-zA-Z0-9._-]*) abort "! Invalid plugin id" ;;
  esac
  case "$MODPLUGIN" in ''|*[!0-9]*) abort "! Invalid axeronPlugin" ;; esac
  [ "$MODPLUGIN" -le "$AXERONVER" ] || abort "! Requires AxManager API >= $MODPLUGIN"
  api_level_arch_detect
  local MODROOT="$AXERONDIR/plugins" MODROOT_UPDATE="$AXERONDIR/plugins_update"
  mkdir -p "$MODROOT" "$MODROOT_UPDATE" || abort "! Cannot create plugin directories"
  ax_target="$MODROOT/$MODID"
  ax_flags="$MODROOT_UPDATE/$MODID"
  MODPATH=$ax_target
  MODPATH_UPDATE=$ax_flags
  [ ! -L "$ax_target" ] && [ ! -L "$ax_flags" ] || abort "! Invalid plugin directory"

  print_title "$MODNAME" "by $MODAUTH"
  print_title "Powered by AxManager"
  if [ -f "$TMPDIR/customize.sh" ]; then
    # Normalize DOS line endings before testing installer directives.
    sed "s/$cr\$//" "$TMPDIR/customize.sh" > "$stage/customize.sh" || abort "! Cannot read customize.sh"
  fi
  if ! grep -q '^SKIPUNZIP=1$' "$stage/customize.sh" 2>/dev/null; then
    ui_print "- Extracting module files"
    ax_unzip -oq "$ZIPFILE" -x 'META-INF/*' 'customize.sh' -d "$stage" >&2 ||
      abort "! Failed to extract plugin"
    ax_install_permissions "$stage" || abort "! Failed to set permissions"
  fi

  if [ -d "$ax_target" ]; then
    mv "$ax_target" "$ax_work/old" || abort "! Cannot back up plugin"
  fi
  mv "$stage" "$ax_target" || abort "! Cannot install plugin"
  ax_new_plugin=1
  if [ -f "$MODPATH/customize.sh" ]; then
    # Source in a subshell so plugins keep the installer helpers/variables,
    # but their exit, traps and shell options cannot skip parent finalization.
    local custom_status
    (
      trap - EXIT HUP INT TERM
      if grep -q '^ASH_STANDALONE=1$' "$MODPATH/customize.sh"; then
        ASH_STANDALONE=1
        export ASH_STANDALONE
        (set -o standalone) 2>/dev/null && set -o standalone
      fi
      . "$MODPATH/customize.sh"
    )
    custom_status=$?
    if [ "$custom_status" -ne 0 ]; then
      ui_print "! customize.sh failed (exit $custom_status)"
      exit "$custom_status"
    fi
  fi
  cd / || abort "! Cannot leave temporary directory"
  [ ! -L "$ax_target" ] && [ -f "$ax_target/module.prop" ] &&
    [ ! -L "$ax_target/module.prop" ] && [ -s "$ax_target/module.prop" ] ||
    abort "! Missing or invalid installed module.prop"
  rm -rf "$ax_target/system/placeholder" "$ax_target/customize.sh" \
    "$ax_target/README.md" "$ax_target"/.git*
  if [ -d "$ax_flags" ]; then
    mv "$ax_flags" "$ax_work/old_flags" || abort "! Cannot back up update markers"
  fi
  mkdir "$ax_flags" || abort "! Cannot create update directory"
  ax_new_flags=1
  touch "$ax_target/update" "$ax_flags/update_install" || abort "! Cannot mark update"
  if [ -n "$AUTO_ENABLE" ] && [ "$AUTO_ENABLE" != true ]; then
    touch "$ax_target/disable" || abort "! Cannot mark disabled"
  fi
  ax_committed=1
  trap - EXIT HUP INT TERM
  ax_install_cleanup
  ui_print "- Done"
}

BOOTMODE=true
