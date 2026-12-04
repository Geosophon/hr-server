#!/usr/bin/env bash
# Ubuntu / Debian. Uses configured OS repositories; does not alter HR configuration.
# Install: sudo bash install_offer_documents_linux.sh
# Check as the backend service user: bash install_offer_documents_linux.sh --check
set -euo pipefail
umask 077
mode="${1:---install}"
if [[ "$#" -gt 1 ]]; then
  echo 'Usage: bash install_offer_documents_linux.sh [--install|--check|--help]' >&2
  exit 2
fi
case "$mode" in
  --help|-h)
    echo 'Ubuntu / Debian: sudo bash install_offer_documents_linux.sh [--install]'
    echo 'Verify without installing (run as backend service user): bash install_offer_documents_linux.sh --check'
    exit 0 ;;
  --install|--check) ;;
  *) echo "Unknown option: $mode" >&2; exit 2 ;;
esac
[[ "$(uname -s)" == Linux ]] || { echo 'This script requires Linux.' >&2; exit 1; }
if [[ "$mode" == --install ]]; then
  [[ -r /etc/os-release ]] || { echo 'Missing /etc/os-release.' >&2; exit 1; }
  . /etc/os-release
  case "${ID:-}" in
    ubuntu|debian) ;;
    *) echo "Unsupported distribution: ${ID:-unknown}. This installer supports Ubuntu / Debian only." >&2; exit 1 ;;
  esac
  [[ "$EUID" -eq 0 ]] || { echo 'Install with: sudo bash install_offer_documents_linux.sh' >&2; exit 1; }
  apt-get update
  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    libreoffice-writer fontconfig fonts-noto-cjk fonts-liberation poppler-utils coreutils
  fc-cache -f
fi
for program in fc-match timeout pdftotext pdftoppm pdffonts; do
  command -v "$program" >/dev/null || { echo "Missing program: $program. Run the installer first." >&2; exit 1; }
done
soffice_path="$(command -v soffice || command -v libreoffice || true)"
[[ -n "$soffice_path" ]] || { echo 'Missing soffice / libreoffice.' >&2; exit 1; }
"$soffice_path" --version
font_family="$(fc-match -f '%{family}' 'Noto Sans CJK SC')"
[[ "$font_family" == *'Noto Sans CJK SC'* ]] || { echo "Chinese font missing; fallback was: $font_family" >&2; exit 1; }
printf 'Chinese font: %s\n' "$font_family"

# Separate profile, writable by the current user. Keep the synthetic output for visual QA.
work_dir="$(mktemp -d /tmp/hr-offer-lo-check.XXXXXXXX)"
trap 'echo "Check failed; inspect synthetic output/logs in: $work_dir" >&2' ERR
mkdir "$work_dir/profile" "$work_dir/word" "$work_dir/pdf"
cat > "$work_dir/smoke.html" <<'HTML'
<!doctype html><html lang="zh-CN"><head><meta charset="UTF-8">
<style>body{font-family:"Noto Sans CJK SC";font-size:12pt}h1{text-align:center}table{border-collapse:collapse;width:100%}td,th{border:1px solid #64748b;padding:8px}</style>
</head><body><h1>录用通知书</h1><p>中文文书转换检查：欢迎加入公司。</p>
<table><tr><th>项目</th><th>内容</th></tr><tr><td>工作地点</td><td>上海</td></tr></table>
<p><strong>此文件仅用于环境检查，不是真实录用文书。</strong></p></body></html>
HTML
convert() {
  local format="$1" output="$2" input="$3" log="$4"
  timeout --kill-after=5s 60s "$soffice_path" \
    "-env:UserInstallation=file://$work_dir/profile" \
    --headless --norestore --convert-to "$format" --outdir "$output" "$input" > "$log" 2>&1 || {
      cat "$log" >&2; return 1;
    }
}
convert docx "$work_dir/word" "$work_dir/smoke.html" "$work_dir/word.log"
[[ -s "$work_dir/word/smoke.docx" ]]
convert pdf:writer_pdf_Export "$work_dir/pdf" "$work_dir/word/smoke.docx" "$work_dir/pdf.log"
[[ -s "$work_dir/pdf/smoke.pdf" ]]
[[ "$(head -c 5 "$work_dir/pdf/smoke.pdf")" == '%PDF-' ]]
pdftotext -layout "$work_dir/pdf/smoke.pdf" "$work_dir/smoke.txt"
grep -Fq '录用通知书' "$work_dir/smoke.txt"
grep -Fq '上海' "$work_dir/smoke.txt"
pdffonts "$work_dir/pdf/smoke.pdf"
pdftoppm -f 1 -singlefile -scale-to 1400 -png "$work_dir/pdf/smoke.pdf" "$work_dir/smoke" >/dev/null 2>&1
trap - ERR
printf '\nPASS: DOCX -> PDF conversion and Chinese text extraction succeeded.\n'
printf 'Review the rendered page for missing glyphs / layout: %s/smoke.png\n' "$work_dir"
printf 'PDF: %s/pdf/smoke.pdf\n' "$work_dir"
printf 'Backend setting: hr.offer.documents.soffice=%s\n' "$soffice_path"
printf 'Also verify as the backend service user, with the same container and environment.\n'
