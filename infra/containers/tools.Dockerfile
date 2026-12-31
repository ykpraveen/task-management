# Tools image for setup, delivery-policy and release-gate: Node plus git (revision checks).
# npm and corepack are removed: these tools run plain scripts and install nothing.
FROM node:24-alpine@sha256:deb5d6677935319519001805859a80efb24b45a7e9e291f574809f3b938eba6f
RUN apk upgrade --no-cache \
 && apk add --no-cache git \
 && git config --system --add safe.directory /workspace \
 && rm -rf /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/corepack \
    /usr/local/bin/npm /usr/local/bin/npx /usr/local/bin/corepack
USER node
WORKDIR /workspace
