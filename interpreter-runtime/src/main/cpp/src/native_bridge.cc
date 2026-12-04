// Designed and developed by 2026 skydoves (Jaewoong Eum)
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
//
// NativeBridge handler implementations (version reporting; decode and run live in decoder.cc and
// dispatch_loop.cc).

#include "hotswan_interp.h"

#include <jni.h>
#include <android/log.h>

#define LOG_TAG "HotSwanV2Native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace hotswan {

jstring NativeBridge_version(JNIEnv* env) {
    // A fixed prefix plus the short build hash. Kotlin reads this to confirm the .so was loaded.
    static constexpr const char* kVersion = "hotswan_interp-" HOTSWAN_BUILD_HASH;
    return env->NewStringUTF(kVersion);
}

}  // namespace hotswan
