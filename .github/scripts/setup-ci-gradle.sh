#!/usr/bin/env bash
set -euo pipefail

mkdir -p "$HOME/.gradle/init.d"

# Put Google's official Maven Central mirror ahead of repo.maven.apache.org on CI runners
# to avoid HTTP 429 rate limits when parallel jobs resolve Gradle plugins and dependencies.
cat > "$HOME/.gradle/init.d/ci-mirrors.gradle" <<'EOF'
allprojects {
    buildscript {
        repositories {
            google()
            maven {
                name = "GoogleMavenCentralMirror"
                url = "https://maven-central.storage-download.googleapis.com/maven2"
            }
        }
    }
    repositories {
        google()
        maven {
            name = "GoogleMavenCentralMirror"
            url = "https://maven-central.storage-download.googleapis.com/maven2"
        }
    }
    tasks.withType(Test).configureEach {
        // Route Robolectric's runtime android-all-instrumented jar download through Google's
        // Maven Central mirror too so parallel CI/release jobs never hit Maven Central HTTP 429.
        systemProperty "robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2"
        systemProperty "robolectric.dependency.repo.id", "google-maven-central-mirror"
    }
}
EOF

cat > "$HOME/.gradle/gradle.properties" <<'EOF'
org.gradle.daemon=false
org.gradle.parallel=true
systemProp.org.gradle.internal.http.connectionTimeout=120000
systemProp.org.gradle.internal.http.socketTimeout=120000
systemProp.org.gradle.internal.http.maxRetries=5
EOF

chmod +x gradlew
