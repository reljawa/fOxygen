#!/usr/bin/env bash
# Run in the clone of your fork. Nothing in this helper publishes a release.
set +x
set -euo pipefail
umask 077
die() { printf '%s\n' "$*" >&2; exit 1; }

# Always address the push remote, even if gh's default is the upstream project.
remote=$(git remote get-url --push origin)
case "$remote" in
    https://github.com/*) repo=${remote#https://github.com/} ;;
    git@github.com:*) repo=${remote#git@github.com:} ;;
    ssh://git@github.com/*) repo=${remote#ssh://git@github.com/} ;;
    *) die "Periksa origin. Gunakan URL GitHub HTTPS atau SSH tanpa token." ;;
esac
repo=${repo%/}
repo=${repo%.git}
[[ "$repo" =~ ^[A-Za-z0-9-]+/[A-Za-z0-9._-]+$ && "${repo,,}" != youngupdatesource/foxygen ]] ||
    die "Arahkan origin ke fork GitHub Anda sendiri."
export GH_HOST=github.com
unset GH_REPO GH_DEBUG
case "${1:-}" in
    build)
        branch=$(git branch --show-current)
        [[ -n "$branch" ]] || die "Pilih cabang yang sudah di-push."
        abi=${2:-universal}
        case "$abi" in universal|arm64-v8a|armeabi-v7a) ;; *) die "ABI tidak didukung." ;; esac
        printf 'Build Release dari %s (%s, %s). Publikasi mati.\n' "$repo" "$branch" "$abi"
        exec gh workflow run build.yml -R "$repo" --ref "$branch" -f build_type=Release -f abi="$abi" -f publish=false
        ;;
    key) shift ;;
    *) die "bash tools/foxygen.sh key [file-keystore alias] | build [universal|arm64-v8a|armeabi-v7a]" ;;
esac

[[ $# == 0 || $# == 2 ]] || die "Untuk key lama, sertakan path keystore dan alias."
dir="$HOME/.config/foxygen"
store=${1:-"$dir/foxygen.p12"}
alias_name=${2:-foxygen}
[[ -n "$alias_name" ]] || die "Alias kosong."
# A missing backup must never silently produce a different certificate.
[[ $# == 0 || -f "$store" ]] || die "Keystore lama tidak ditemukan."
pin=$(gh variable list -R "$repo" --json name,value --jq '.[] | select(.name=="FOXYGEN_CERT_SHA256") | .value')
mkdir -p "$dir"
chmod 700 "$dir"
tmp=$(mktemp -d "$dir/.sign-XXXXXXXX")
trap 'rm -rf -- "$tmp"' EXIT
if [[ ! -e "$store" && ! -L "$store" ]]; then
    names=$(gh secret list -R "$repo" --json name --jq '.[].name')
    if [[ -n "$pin" ]] || grep -Eq '^(KEYSTORE_B64|KEYSTORE_PASSWORD|KEY_ALIAS|KEY_PASSWORD)$' <<<"$names"; then
        die "Repo sudah punya konfigurasi signing. Coba build dahulu atau gunakan keystore asli beserta aliasnya."
    fi
    printf 'Akan membuat key baru di %s. Jika punya key lama, batalkan dengan Ctrl+C.\n' "$store"
    read -rsp 'Password baru (minimal 12 karakter ASCII, simpan di tempat aman) > ' sp; echo
    read -rsp 'Ulangi password > ' confirm; echo
    [[ "$sp" == "$confirm" && ${#sp} -ge 12 ]] || die "Password terlalu pendek atau tidak sama."
    unset confirm
    SP="$sp" keytool -genkeypair -storetype PKCS12 -keystore "$tmp/new.p12" \
        -alias "$alias_name" -keyalg RSA -keysize 3072 -validity 10000 \
        -storepass:env SP -dname "CN=fOxygen"
    # Termux may deny hard links. Rename inside the same private directory.
    # Some versions of mv -n report success even if another setup won.
    if ! mv -nT -- "$tmp/new.p12" "$store" || [[ -e "$tmp/new.p12" || ! -s "$store" ]]; then
        die "Key baru tidak tersimpan. Periksa $store dan jalankan ulang. Secret GitHub belum diubah."
    fi
    kp=$sp
    printf 'Cadangkan %s di lokasi terenkripsi di luar Termux.\n' "$store"
else
    [[ -r "$store" && -f "$store" ]] || die "Keystore tidak dapat dibaca."
    read -rsp 'Password keystore > ' sp; echo
    read -rsp 'Password key (Enter jika sama) > ' kp; echo
    kp=${kp:-$sp}
fi

# Export just the selected private entry with a separate, random CI password.
# Neither the local password nor other entries leave this device.
ci_pass=$(od -An -v -N32 -tx1 /dev/urandom | tr -d ' \n')
[[ ${#ci_pass} == 64 ]] || die "Gagal menyiapkan password untuk CI."
SP="$sp" KP="$kp" DST="$ci_pass" keytool -importkeystore -noprompt \
    -srckeystore "$store" -srcalias "$alias_name" -srcstorepass:env SP -srckeypass:env KP \
    -destkeystore "$tmp/ci.p12" -deststoretype PKCS12 -destalias foxygen \
    -deststorepass:env DST -destkeypass:env DST
unset sp kp
fingerprint=$(DST="$ci_pass" keytool -exportcert -keystore "$tmp/ci.p12" -storepass:env DST \
    -alias foxygen | sha256sum | cut -d' ' -f1)
[[ -z "$pin" || "${pin,,}" == "$fingerprint" ]] || die "Sertifikat berbeda dari pin di GitHub. Tidak ada secret yang diubah."
printf 'Repo tujuan %s\nSHA-256 sertifikat %s\n' "$repo" "$fingerprint"
read -rp 'Kirim salinan key ini ke GitHub Actions Secrets dan set pin di repo tersebut? Ketik YA > ' ok
[[ "$ok" == YA ]] || die "Dibatalkan. Tidak ada perubahan di GitHub."
# Pin first. An interrupted update cannot publish with a different signer.
gh variable set FOXYGEN_CERT_SHA256 -R "$repo" --body "$fingerprint"
printf '%s' "$ci_pass" | gh secret set KEYSTORE_PASSWORD -R "$repo"
printf '%s' "$ci_pass" | gh secret set KEY_PASSWORD -R "$repo"
printf '%s' foxygen | gh secret set KEY_ALIAS -R "$repo"
base64 -w 0 "$tmp/ci.p12" | gh secret set KEYSTORE_B64 -R "$repo"
echo "Selesai. Untuk update berikutnya cukup jalankan bash tools/foxygen.sh build"
