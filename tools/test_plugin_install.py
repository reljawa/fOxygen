"""Host smoke tests. No root or device needed. Pass BUSYBOX=/path/to/busybox to test ash."""
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
FUNCTIONS = ROOT / "manager/src/main/assets/scripts/functions.sh"
CPP = ROOT / "server/src/main/cpp/install_permissions.cpp"
BUSYBOX = os.environ.get("BUSYBOX")
SHELL = [BUSYBOX, "ash"] if BUSYBOX else ["sh"]


def build_helper(folder):
    source = folder / "host.cpp"
    source.write_text("""
#include <unistd.h>
#include <cstring>
int install_permissions(uid_t, gid_t);
int main(int argc, char **argv) {
    if (argc != 2 || strcmp(argv[1], "--install-perms")) return 2;
    return install_permissions(getuid(), getgid());
}
""")
    helper = folder / "libaxeron.so"
    subprocess.run(["c++", "-std=c++17", "-Wall", "-Wextra", "-Werror", "-Os",
                    str(CPP), str(source), "-o", str(helper)], check=True)
    return helper


def main(tmp):
    helper = build_helper(tmp)
    # No real chown for fallback tests. Fail if a non-default owner is requested.
    for tool, script in {
        "getprop": 'case "$1" in ro.build.version.sdk) echo 35;; *) echo arm64-v8a;; esac',
        "chown": '[ "$1" = "2000:2000" ]',
    }.items():
        path = tmp / tool
        path.write_text("#!/bin/sh\n" + script + "\n")
        path.chmod(0o755)
    if BUSYBOX:
        stub = tmp / "libbusybox.so"
        stub.write_text('#!/bin/sh\nexec "$BUSYBOX" "$@"\n')
        stub.chmod(0o755)
    work = tmp / "app dir"
    work.mkdir()
    target = work / "plugins/test.id"
    flags = work / "plugins_update/test.id"
    archive = tmp / "plugin file.zip"
    search = (str(Path(BUSYBOX).parent) + ":" if BUSYBOX else "") + os.environ["PATH"]
    env = dict(os.environ, AXERON="true", AXERONDIR=str(work), AXERONLIB=str(tmp),
               TMPDIR=str(work), AXERONVER="30000", PATH=f"{tmp}:{search}",
               FUNCTIONS=str(FUNCTIONS), ZIPFILE=str(archive), AX_SYSTEM_DIRS="/usr/bin /bin")

    def make(custom=None, plugin_id="test.id", api="30000", data="new"):
        with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as z:
            z.writestr("module.prop", f"id={plugin_id}\r\nname=Plugin test\r\nauthor=Me\r\naxeronPlugin={api}")
            if custom is not None:
                z.writestr("customize.sh", custom)
            z.writestr("bin/a file", data)
            z.writestr("META-INF/signature", "ignore")

    def run(ok=True, native=True, auto=True, code=None):
        child = subprocess.run(SHELL + ["-c", '. "$FUNCTIONS"; install_plugin "$AUTO"; exit 0'],
                               env=dict(env, AX_INSTALL_PERMS=str(int(native)), AUTO=str(auto).lower()),
                               text=True, capture_output=True, timeout=20)
        assert (child.returncode == 0) == ok, (child.stdout, child.stderr, child.returncode)
        if code is not None:
            assert child.returncode == code, (child.returncode, child.stdout, child.stderr)
        assert not list(work.glob(".install.*")), "staging directory leaked"
        if ok:
            assert child.stdout.splitlines()[-1] == "- Done", child.stdout
            assert (target / "update").is_file() and (flags / "update_install").is_file()
            assert not (target / "customize.sh").exists()
        else:
            assert "- Done" not in child.stdout
            assert (target / "bin/a file").read_text() == "old"
            assert (flags / "keep").is_file(), "previous update markers lost"
        return child.stdout

    make(data="old")
    run(auto=False)
    assert (target / "disable").exists() and (target / "update").exists()
    assert (flags / "update_install").exists() and not (target / "META-INF/signature").exists()
    assert (target / "bin/a file").stat().st_mode & 0o777 == 0o755
    (flags / "keep").touch()

    for bad in ["", ".", "..", "../bad", "x/y", "bad id"]:
        make(plugin_id=bad)
        run(False)
    for bad in ["bad", "30001"]:
        make(api=bad)
        run(False)
    archive.write_bytes(b"broken")
    run(False)
    make('abort "stop"\n')
    assert "stop" in run(False, code=1)
    make('exit 7\n')
    assert "customize.sh failed (exit 7)" in run(False, code=7)
    make('return 8\n')
    run(False, code=8)
    make('trap - EXIT\nax_committed=1\nexit 9\n')
    run(False, code=9)
    make('set -e\nfalse\nui_print "unreachable"\n')
    assert "unreachable" not in run(False, code=1)
    make('SKIPUNZIP=1\ntrue\n')
    run(False)
    make('SKIPUNZIP=1\nexit 0\n')
    run(False, code=1)
    make(': > "$MODPATH/module.prop"\nexit 0\n')
    run(False, code=1)
    # No Android commands. The last line deliberately has no trailing newline.
    # A successful plugin exit must resume the parent's commit, not its EXIT trap.
    make('echo ok > "$MODPATH/custom"\nrm -f "$MODPATH/customize.sh"\n'
         'wait; [ -n "$AXERON" ] && ui_print "- Please reboot" && exit 0', api="13000")
    assert "- Please reboot\n- Done" in run(auto=False, code=0)
    assert (target / "bin/a file").read_text() == "new"
    assert (target / "custom").read_text().strip() == "ok"
    assert (target / "disable").is_file() and not (flags / "keep").exists()
    make('exit 0\n')
    run(native=False, code=0)
    assert not (target / "disable").exists()
    make('return 0\n')
    run(code=0)
    make('ASH_STANDALONE=1\r\n[ "$ARCH" = arm64 ] || abort "ABI"\r\necho ok > "$MODPATH/custom"\r\n')
    run()
    assert (target / "custom").read_text().strip() == "ok"
    assert not (target / "disable").exists()
    make('SKIPUNZIP=1\r\ncp "$TMPPROP" "$MODPATH/module.prop"\r\nexit 0\r\n')
    run()
    assert not (target / "bin").exists()
    make()
    run(native=False)
    assert (target / "bin/a file").read_text() == "new"
    assert (target / "bin/a file").stat().st_mode & 0o777 == 0o755

    outside = tmp / "outside"
    outside.touch(mode=0o600)
    (target / "symlink").symlink_to(outside)
    subprocess.run([helper, "--install-perms"], cwd=target, check=True)
    assert outside.stat().st_mode & 0o777 == 0o600
    os.link(outside, target / "hardlink")
    assert subprocess.run([helper, "--install-perms"], cwd=target, capture_output=True).returncode != 0
    assert outside.stat().st_mode & 0o777 == 0o600
    print("PASS: commit / rollback / exit / return / SKIPUNZIP / abort / invalid ZIP, ID, API / fallback / links")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as path:
        main(Path(path))
