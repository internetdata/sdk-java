#!/bin/bash

# Publishes to Maven Central through the Central Portal from inside the official
# Maven image, so a release needs nothing installed locally beyond docker. The
# release workflow does the same steps on a tag; this is the manual path for a
# first release or when Actions is not an option.
#
#   ./scripts/publish.sh            # build, sign, upload
#   DRY_RUN=1 ./scripts/publish.sh  # build and sign, upload nothing
#
# Required, all as environment variables so no secret is written to disk:
#   CENTRAL_TOKEN_USERNAME  user token from https://central.sonatype.com/account
#   CENTRAL_TOKEN_PASSWORD
#   GPG_PRIVATE_KEY         ASCII-armored private key (gpg --armor --export-secret-keys)
#   GPG_PASSPHRASE          passphrase for that key, empty string if there is none
#
# Central will reject the upload until the io.internetdata namespace is verified.
# Verification is a one-off DNS TXT record on internetdata.io, added from
# https://central.sonatype.com/publishing/namespaces; nothing can be published to
# a groupId before that lands.

set -euo pipefail

cd "$(dirname "$0")/.."

: "${CENTRAL_TOKEN_USERNAME:?set CENTRAL_TOKEN_USERNAME to a Central Portal user token}"
: "${CENTRAL_TOKEN_PASSWORD:?set CENTRAL_TOKEN_PASSWORD to a Central Portal user token}"
: "${GPG_PRIVATE_KEY:?set GPG_PRIVATE_KEY to an ASCII-armored private key}"
: "${GPG_PASSPHRASE?set GPG_PASSPHRASE to the key passphrase, or the empty string}"

# The 3.9 line: Maven 3.10 stages maven-metadata-local.xml, which the Central plugin
# does not strip, and Central refuses the bundle (2.4.0, 2026-10-09).
MAVEN_IMAGE="${MAVEN_IMAGE:-maven:3.9.16-eclipse-temurin-21}"
M2_DIR="${M2_DIR:-${HOME}/.m2}"
DRY_RUN="${DRY_RUN:-}"

goal="deploy"
if [ -n "$DRY_RUN" ] ; then
    goal="verify"
fi

mkdir -p "$M2_DIR"

# A repository linked to another disk is mounted over its link as well, whatever the link's text (a
# relative path, another link): otherwise it dangles in the container, and Maven cannot create its
# local repository.
mounts=(-v "$PWD:/w" -v "$M2_DIR:/root/.m2")
if [ -L "$M2_DIR/repository" ] ; then
    repository="$(readlink -f "$M2_DIR/repository")"
    mkdir -p "$repository"
    mounts+=(-v "${repository}:/root/.m2/repository")
fi

# settings.xml interpolates ${env.*} at read time, so the credentials stay in the
# environment and never land in the mounted cache directory. Each secret reaches
# docker by NAME: a value on its command line is visible to ps for the whole run.
export MAVEN_GPG_PASSPHRASE="$GPG_PASSPHRASE"
docker run --rm \
    "${mounts[@]}" \
    -w /w \
    -e CENTRAL_TOKEN_USERNAME \
    -e CENTRAL_TOKEN_PASSWORD \
    -e GPG_PRIVATE_KEY \
    -e MAVEN_GPG_PASSPHRASE \
    "$MAVEN_IMAGE" bash -euc "
        cat > /tmp/settings.xml <<'XML'
<settings>
  <servers>
    <server>
      <id>central</id>
      <username>\${env.CENTRAL_TOKEN_USERNAME}</username>
      <password>\${env.CENTRAL_TOKEN_PASSWORD}</password>
    </server>
  </servers>
</settings>
XML
        printf '%s' \"\$GPG_PRIVATE_KEY\" | gpg --batch --import
        mvn -B -Duser.home=/root -s /tmp/settings.xml -Prelease ${goal}
    "
