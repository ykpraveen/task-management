#!/bin/sh
# Container image vulnerability scan with Trivy (T106).
#   docker compose build && docker compose --profile tools build
#   docker compose --profile security run --rm scan-images
#
# Scans every image a service of compose.yaml or infra/supabase/compose.yaml runs, except the
# test and security profiles: the upstream Supabase, Envoy and Mailpit images by their pinned
# digests, and the locally built task-management/* images through the mounted Docker socket
# (build them first). Writes reports/security/images/<name>.json per image and
# reports/security/images.json, an index of image, digest and report. Any image that cannot
# be scanned fails the whole scan.
set -u
. /workspace/scripts/security/lib.sh

start_scan images
version=$(trivy --version 2>/dev/null | awk '/^Version:/ { print $2; exit }')
mkdir -p "$REPORT_DIR/images"
rm -f "$REPORT_DIR/images/"*.json

# Service-level `image:` values, skipping services whose profiles are only test or security.
list_images() {
  awk '
    /^services:/ { in_services = 1; next }
    /^[^ #]/ { if (in_services) flush(); in_services = 0 }
    in_services && /^  [A-Za-z0-9_-]+:[ ]*$/ { flush(); svc = $1; next }
    in_services && /^    image:/ { img = $2 }
    in_services && /^    profiles:/ { prof = $0 }
    function flush() {
      if (svc != "" && img != "" && (prof == "" || prof !~ /"(test|security)"/ || prof ~ /"(tools|admin|email-capture)"/))
        print img
      svc = ""; img = ""; prof = ""
    }
    END { flush() }
  ' /workspace/compose.yaml /workspace/infra/supabase/compose.yaml | sort -u
}

images=$(list_images)
[ -n "$images" ] || { echo "images: no images found in the Compose files" >&2; finish_scan trivy "${version:-unknown}" 1; }

code=0
index=""
for image in $images; do
  name=$(printf '%s' "${image%@*}" | tr '/:' '__')
  report="images/$name.json"
  echo "images: scanning $image"
  if trivy image \
      --scanners vuln \
      --exit-code 0 \
      --format json \
      --output "$REPORT_DIR/$report" \
      "$image"; then
    digest=${image#*@}
    [ "$digest" != "$image" ] || digest=local
    index="$index${index:+,}{\"image\":\"$image\",\"digest\":\"$digest\",\"report\":\"$report\"}"
  else
    echo "images: could not scan $image (is it built or pullable?)" >&2
    code=1
  fi
done
printf '{"images":[%s]}\n' "$index" > "$REPORT_DIR/images.json"
finish_scan trivy "${version:-unknown}" "$code" images.json
