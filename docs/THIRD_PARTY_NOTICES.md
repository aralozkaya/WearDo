# Third-Party Notices & License Compliance Ledger

WearDo strictly enforces **permissive open-source licensing** (Apache-2.0, MIT, BSD-2-Clause / FreeBSD, BSD-3-Clause, and EPL-1.0 for test runners). Copyleft GPLv3/AGPLv3 libraries (such as `ical4android`, `dav4jvm`, and `davx5-ose`) are explicitly excluded from all modules.

---

## 1. Dependency Attribution Table

| Library | Maven Coordinate & Version | License (SPDX) | Copyright / Author | Source URL | Modules Used In |
|---|---|---|---|---|---|
| **Android Gradle Plugin (AGP)** | `com.android.tools.build:gradle:9.5.3` | Apache-2.0 | Google LLC / AOSP | https://developer.android.com/studio/releases/gradle-plugin | Root build |
| **Gradle Foojay Toolchain Resolver** *(settings plugin, build only)* | `org.gradle.toolchains.foojay-resolver-convention:1.0.0` | Apache-2.0 | Gradle Inc. | https://github.com/gradle/foojay-toolchains | `settings.gradle.kts` |
| **Kotlin Stdlib, Compiler, Serialization & Compose Plugins** | `org.jetbrains.kotlin:*:2.4.21` | Apache-2.0 | JetBrains s.r.o. and Kotlin Contributors | https://github.com/JetBrains/kotlin | All modules |
| **KSP (Kotlin Symbol Processing)** | `com.google.devtools.ksp:2.3.6` | Apache-2.0 | Google LLC | https://github.com/google/ksp | `:shared:data` |
| **Kotlinx Coroutines** | `org.jetbrains.kotlinx:kotlinx-coroutines-{core,android,play-services,test}:1.11.0` | Apache-2.0 | JetBrains s.r.o. | https://github.com/Kotlin/kotlinx.coroutines | `:shared:caldav`, `:shared:data`, `:shared:sync`, `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear`, `:e2e` |
| **Kotlinx Serialization JSON** | `org.jetbrains.kotlinx:kotlinx-serialization-{json,core}:1.11.0` | Apache-2.0 | JetBrains s.r.o. | https://github.com/Kotlin/kotlinx.serialization | `:shared:model`, `:shared:data`, `:shared:sync` |
| **biweekly** | `net.sf.biweekly:biweekly:0.6.8` | BSD-2-Clause (FreeBSD) | Michael Angstadt | https://github.com/mangstadt/biweekly | `:shared:caldav` |
| **vinnie** *(transitive of biweekly)* | `com.github.mangstadt:vinnie:2.0.2` | MIT | Michael Angstadt | https://github.com/mangstadt/vinnie | `:shared:caldav` |
| **Jackson Core** *(transitive of biweekly)* | `com.fasterxml.jackson.core:jackson-core:2.16.1` | Apache-2.0 | FasterXML, LLC | https://github.com/FasterXML/jackson-core | `:shared:caldav` |
| **OkHttp & MockWebServer3** | `com.squareup.okhttp3:{okhttp,mockwebserver3,mockwebserver3-junit4}:5.3.2` | Apache-2.0 | Square, Inc. | https://github.com/square/okhttp | `:shared:caldav`, `:shared:sync` (test), `:mobile:feature` (test), `:mobile` (test), `:wear:feature` (test) |
| **Okio** *(transitive of OkHttp & DataStore)* | `com.squareup.okio:okio:3.16.4` (`:shared:caldav`), `com.squareup.okio:okio:3.17.0` (`:shared:data`, `:shared:sync`, `:mobile`, `:wear`) | Apache-2.0 | Square, Inc. | https://github.com/square/okio | `:shared:caldav`, `:shared:data`, `:shared:sync`, `:mobile`, `:wear:feature`, `:wear` |
| **AndroidX Core KTX** | `androidx.core:core-ktx:1.19.1` | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:shared:data`, `:shared:sync`, `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear`, `:e2e` |
| **AndroidX Activity, Lifecycle & Navigation Compose** | `androidx.activity:activity-compose:1.13.0`, `androidx.lifecycle:lifecycle-*:2.11.1`, `androidx.navigation:navigation-compose:2.10.2`, `androidx.navigation:navigation-{common,runtime,compose}:2.6.0` *(transitive of Wear Compose Navigation)* | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear` |
| **Jetpack Compose BOM & Material 3 Expressive** | `androidx.compose:compose-bom:2026.11.01`, `androidx.compose.material3:material3:1.5.0`, `androidx.compose.ui:ui*:1.13.0` *(selected Material Icons Rounded vector paths vendored directly in `WatchIcons.kt` / `CompanionIcons.kt` under Apache-2.0 to eliminate the ~35 MB `material-icons-extended` dependency)* | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear`, `:e2e` |
| **AndroidX Graphics Shapes & Path** *(transitive of Material 3 Expressive)* | `androidx.graphics:graphics-shapes-android:1.0.1`, `androidx.graphics:graphics-path:1.1.0` | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear` |
| **Wear Compose Material 3, Foundation & Navigation** | `androidx.wear.compose:compose-{material3,material,material-core,foundation,navigation,ui-tooling}:1.7.2`, `androidx.wear:wear-tooling-preview:1.0.0` | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:wear:feature`, `:wear` |
| **AndroidX Room** | `androidx.room:room-{runtime,ktx,compiler,testing}:2.8.5` | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:shared:data`, `:shared:sync` (test), `:mobile:feature`, `:wear:feature` |
| **AndroidX SQLite** *(transitive of Room)* | `androidx.sqlite:sqlite:2.6.2`, `androidx.sqlite:sqlite-framework:2.6.2` | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:shared:data`, `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear` |
| **AndroidX DataStore Preferences & Tink** | `androidx.datastore:datastore-{preferences,tink}:1.3.0` (`datastore-preferences-external-protobuf:1.3.0` transitive) | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:shared:data`, `:shared:sync` (test), `:mobile:feature`, `:wear:feature` |
| **Google Tink Android** *(transitive of DataStore Tink)* | `com.google.crypto.tink:tink-android:1.20.0` | Apache-2.0 | Google LLC | https://github.com/tink-crypto/tink-java | `:shared:data`, `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear` |
| **Gson** *(transitive of Tink Android)* | `com.google.code.gson:gson:2.13.2` | Apache-2.0 | Google LLC | https://github.com/google/gson | `:shared:data`, `:mobile`, `:wear` |
| **JSR-305** *(transitive of Tink Android)* | `com.google.code.findbugs:jsr305:3.0.2` | Apache-2.0 | FindBugs / JSR-305 Contributors | https://github.com/findbugsproject/findbugs | `:shared:data`, `:mobile`, `:wear` |
| **Error Prone Annotations** *(transitive of Tink, Gson & Guava)* | `com.google.errorprone:error_prone_annotations:2.41.0` | Apache-2.0 | Google LLC | https://github.com/google/error-prone | `:shared:data`, `:mobile`, `:wear:feature`, `:wear` |
| **Guava ListenableFuture** *(transitive of AndroidX Core/Concurrent)* | `com.google.guava:listenablefuture:1.0` | Apache-2.0 | Google LLC | https://github.com/google/guava | `:shared:data`, `:shared:sync`, `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear` |
| **AndroidX Concurrent Futures** | `androidx.concurrent:concurrent-futures-ktx:1.2.0`, `androidx.concurrent:concurrent-futures-ktx:1.3.0` *(transitive)*, `androidx.concurrent:concurrent-futures:1.3.0` *(transitive)* | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:shared:sync`, `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear` |
| **JSpecify Annotations** *(transitive of AndroidX Core/Room/ProtoLayout)* | `org.jspecify:jspecify:1.0.0` | Apache-2.0 | JSpecify Contributors | https://jspecify.dev | `:shared:data`, `:shared:sync`, `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear` |
| **JetBrains Annotations** *(transitive of Kotlin Stdlib & Coroutines)* | `org.jetbrains:annotations:23.0.0` | Apache-2.0 | JetBrains s.r.o. | https://github.com/JetBrains/java-annotations | All modules |
| **Kotlinx Atomicfu** *(transitive of DataStore)* | `org.jetbrains.kotlinx:atomicfu:0.28.0` | Apache-2.0 | JetBrains s.r.o. | https://github.com/Kotlin/kotlinx-atomicfu | `:shared:data`, `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear` |
| **AndroidX WorkManager** | `androidx.work:work-{runtime-ktx,testing}:2.12.0` | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:shared:sync`, `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear` |
| **Wear Remote Interactions, Wear & Wear Core** | `androidx.wear:wear-remote-interactions:1.2.0`, `androidx.wear:wear-core:1.0.0` (`:mobile`), `androidx.wear:wear-core:1.1.0` (`:wear`), `androidx.wear:wear:1.3.0` *(transitive)* | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear` |
| **Wear Tiles & ProtoLayout Material 3** | `androidx.wear.tiles:tiles{,-proto,-renderer,-testing}:1.6.2`, `androidx.wear.protolayout:protolayout{,-expression,-expression-pipeline,-material-core,-material3,-proto,-renderer,-testing}:1.4.2` | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:wear:feature`, `:wear` |
| **Wear ProtoLayout External Protobuf** *(transitive of ProtoLayout Proto)* | `androidx.wear.protolayout:protolayout-external-protobuf:1.4.2` | BSD-3-Clause | Google LLC / AOSP | https://androidx.dev | `:wear:feature`, `:wear` |
| **Wear Watch Face Complications** | `androidx.wear.watchface:watchface-complications{,-data,-data-source,-data-source-ktx}:1.3.0` | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:wear:feature`, `:wear` |
| **AndroidX Preference & VectorDrawable Seekable** *(transitive of Complications & ProtoLayout)* | `androidx.preference:preference:1.1.0`, `androidx.vectordrawable:vectordrawable-seekable:1.0.0` | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:wear:feature`, `:wear` |
| **Google Guava (JRE & Android)** *(transitive of Truth, Tiles/ProtoLayout Renderer)* | `com.google.guava:guava:33.2.1-jre`, `com.google.guava:guava:33.7.2-jre` / `33.7.2-android`, `com.google.guava:failureaccess:1.0.2` / `1.0.3`, `com.google.j2objc:j2objc-annotations:3.0.0` | Apache-2.0 | Google LLC | https://github.com/google/guava | All modules (test), `:wear:feature`, `:wear` (test) |
| **Checker Framework Qual** *(transitive of Guava)* | `org.checkerframework:checker-qual:3.42.0` | MIT | Checker Framework Developers | https://checkerframework.org | `:wear:feature`, `:wear` (test) |
| **Google Play Services Wearable** | `com.google.android.gms:play-services-wearable:20.0.1`, `play-services-base:18.5.0`, `play-services-basement:18.9.0` (`:wear`) / `18.10.0` (`:mobile`), `play-services-tasks:18.2.0` *(transitives)* | Android Software Development Kit License | Google LLC | https://developers.google.com/android/guides/overview | `:shared:sync`, `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear` |
| **JUnit 4** *(test only)* | `junit:junit:4.13.2` | EPL-1.0 | JUnit Team | https://junit.org/junit4/ | All modules (test) |
| **Google Truth** *(test only)* | `com.google.truth:truth:1.4.5` | Apache-2.0 | Google LLC | https://truth.dev | All modules (test) |
| **Robolectric** *(test only)* | `org.robolectric:robolectric:4.18.1` | MIT | Robolectric Contributors | https://robolectric.org | `:shared:data`, `:shared:sync`, `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear`, `:e2e` (test) |
| **AndroidX Test & Espresso** *(test only)* | `androidx.test:core*:1.7.0`, `androidx.test.ext:junit:1.3.0`, `androidx.test.espresso:espresso-core:3.7.0` | Apache-2.0 | Google LLC / AOSP | https://androidx.dev | `:shared:data`, `:shared:sync`, `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear`, `:e2e` (test) |

---

## 2. License Texts & Copyright Notices

### 2.1 BSD-2-Clause (FreeBSD) — `net.sf.biweekly:biweekly:0.6.8`

```text
Copyright (c) 2013-2024, Michael Angstadt
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this
   list of conditions and the following disclaimer.
2. Redistributions in binary form must reproduce the above copyright notice,
   this list of conditions and the following disclaimer in the documentation
   and/or other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR
ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

### 2.2 MIT License — `com.github.mangstadt:vinnie:2.0.2`, `org.robolectric:robolectric:4.18.1` & `org.checkerframework:checker-qual:3.42.0`

```text
Copyright (c) 2016 Michael Angstadt (vinnie)
Copyright (c) 2010 Xtreme Labs and Pivotal Labs (Robolectric)
Copyright (c) 2004-present Checker Framework developers (checker-qual)

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

### 2.3 Apache License 2.0 — AndroidX, Jetpack Compose, Room, SQLite, DataStore, Tink, Gson, Guava, OkHttp, Okio, Jackson Core, Kotlin, KSP, Truth & Transitive Annotations

All Apache-2.0 licensed dependencies listed in Section 1 are distributed under the Apache License, Version 2.0:
https://www.apache.org/licenses/LICENSE-2.0

### 2.4 Eclipse Public License 1.0 (Test-Only) — `junit:junit:4.13.2`

JUnit 4 is used strictly in `testImplementation` scopes and is not packaged into release APKs. It is distributed under the Eclipse Public License 1.0:
https://www.eclipse.org/legal/epl-v10.html

### 2.5 Android Software Development Kit License — Google Play Services (`play-services-wearable`, `play-services-base`, `play-services-basement`, `play-services-tasks`)

Google Play Services SDK libraries are licensed by Google LLC under the Android Software Development Kit License:
https://developer.android.com/studio/terms

### 2.6 BSD-3-Clause — `androidx.wear.protolayout:protolayout-external-protobuf:1.4.2`

```text
Copyright (c) The Android Open Source Project / Google LLC
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice,
   this list of conditions and the following disclaimer.
2. Redistributions in binary form must reproduce the above copyright notice,
   this list of conditions and the following disclaimer in the documentation
   and/or other materials provided with the distribution.
3. Neither the name of Google Inc. nor the names of its contributors may be
   used to endorse or promote products derived from this software without
   specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE
LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
POSSIBILITY OF SUCH DAMAGE.
```

---

## 3. Clean-Room Protocol & Interoperability Contract Notices

WearDo includes **no** GPLv3 or AGPLv3 library linkage, dependencies, or source code (`davx5-ose`, `ical4android`, `dav4jvm`, or OpenTasks libraries). Interoperability with external Android CalDAV clients and task providers is implemented strictly through clean-room Android IPC (`Intent`, `ContentProvider` URIs, column/MIME constants, and `<queries>` manifest declarations) for iCalendar task synchronization:

- **DAVx⁵ (`at.bitfire.davdroid`)**
  - **Attribution & Upstream**: DAVx⁵ by bitfire web engineering (`https://www.davx5.com` / `https://github.com/bitfireAT/davx5-ose`).
  - **Clean-Room Integration**: Explicit Android login `Intent` targeting `at.bitfire.davdroid.ui.setup.LoginActivity` in `shared/sync/src/main/kotlin/org/aralozkaya/weardo/shared/sync/Davx5SetupHelper.kt`, paired with `<queries>` package visibility for `at.bitfire.davdroid` in `WearDoCompanion/app/src/main/AndroidManifest.xml`. No DAVx⁵ source code or GPLv3/AGPLv3 library artifacts are linked or packaged.

- **OpenTasks / `org.dmfs.tasks` Provider Contract**
  - **Attribution & Upstream**: OpenTasks task-provider contract by Marten Gajda / dmfs (`https://github.com/dmfs/opentasks`).
  - **Clean-Room Integration**: Clean-room `ContentProvider` interoperability contract constants for authority `org.dmfs.tasks` (`content://org.dmfs.tasks/{tasklists,tasks,alarms,properties}`), permissions (`org.dmfs.permission.READ_TASKS`, `org.dmfs.permission.WRITE_TASKS`), and MIME types (`vnd.android.cursor.item/org.dmfs.tasks.{category,relation,alarm}`) in `shared/sync/src/main/kotlin/org/aralozkaya/weardo/shared/sync/DmfsTasksBridge.kt`, together with `<uses-permission>` and `<queries>` declarations in `WearDoCompanion/app/src/main/AndroidManifest.xml`. No OpenTasks library dependencies or GPLv3/AGPLv3 code are linked or packaged.
