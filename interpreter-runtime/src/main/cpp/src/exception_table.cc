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
// Exception table and jclass cache implementation.

#include "exception_table.h"

#include <jni.h>

namespace hotswan {

jclass JClassCache::get(JNIEnv* env, const char* internal_name) {
    if (env == nullptr || internal_name == nullptr) return nullptr;
    auto it = cache_.find(internal_name);
    if (it != cache_.end()) return it->second;

    // Resolve and promote to a global ref so it survives this JNI call.
    jclass local = env->FindClass(internal_name);
    if (local == nullptr) {
        env->ExceptionClear();
        return nullptr;
    }
    auto global = reinterpret_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    if (global == nullptr) return nullptr;
    cache_.emplace(internal_name, global);
    return global;
}

void JClassCache::reset(JNIEnv* env) {
    if (env != nullptr) {
        for (auto& kv : cache_) {
            env->DeleteGlobalRef(kv.second);
        }
    }
    cache_.clear();
}

HandlerLookup find_handler(
    const TryCatchEntry* entries,
    int32_t entry_count,
    int32_t throw_pc,
    JNIEnv* env,
    jthrowable thrown,
    const char* const* catch_class_names,
    JClassCache& jclass_cache) {
    // Fast path: no handlers in this method.
    if (entry_count == 0 || entries == nullptr) {
        return HandlerLookup{ /*handler_pc=*/ -1 };
    }

    for (int32_t i = 0; i < entry_count; ++i) {
        const TryCatchEntry& e = entries[i];
        if (throw_pc < e.start_pc || throw_pc >= e.end_pc) continue;

        // Catch-all (Kotlin's try-finally lowering emits catch_class_id = -1).
        if (e.catch_class_id < 0) {
            return HandlerLookup{ /*handler_pc=*/ e.handler_pc };
        }

        // Resolve the catch type and check assignability.
        if (env == nullptr || thrown == nullptr || catch_class_names == nullptr) continue;
        const char* catch_name = catch_class_names[e.catch_class_id];
        if (catch_name == nullptr) continue;
        jclass catch_cls = jclass_cache.get(env, catch_name);
        if (catch_cls == nullptr) continue;
        if (env->IsInstanceOf(thrown, catch_cls) == JNI_TRUE) {
            return HandlerLookup{ /*handler_pc=*/ e.handler_pc };
        }
    }
    return HandlerLookup{ /*handler_pc=*/ -1 };
}

}  // namespace hotswan
