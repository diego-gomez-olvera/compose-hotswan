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
// Native packed try-catch table and jclass resolution cache.
//
// Finding a handler is an O(k) scan over a packed array of k entries, instead of the Kotlin
// [ExceptionTable.findHandler] walk; a method with no handlers returns early on `count == 0`.
//
// jclass cache: `IsAssignableFrom` against a class name normally needs a `FindClass` first. `jclass`
// global refs are cached by internal name, so a recurring throw of the same exception type skips the
// lookup.

#pragma once

#include <cstdint>
#include <jni.h>
#include <unordered_map>
#include <string>

namespace hotswan {

// One packed try-catch entry: 16 bytes, so 4 entries fit in a 64-byte cache line.
struct TryCatchEntry {
    int32_t start_pc;        // inclusive
    int32_t end_pc;          // exclusive
    int32_t handler_pc;
    int32_t catch_class_id;  // -1 = catch-all (Kotlin try-finally lowering);
                             // otherwise index into NativeMethod.catch_class_names
};

// Result of [find_handler]. `handler_pc == -1` means no match, so the exception propagates.
struct HandlerLookup {
    int32_t handler_pc;
};

// jclass cache keyed by JVM internal name. Stores global refs so they survive across JNI calls. Cleared
// via [reset] (in practice only at destruction, since the cache lives for the process).
class JClassCache {
public:
    JClassCache() = default;
    ~JClassCache() { reset(nullptr); }

    JClassCache(const JClassCache&) = delete;
    JClassCache& operator=(const JClassCache&) = delete;

    // Resolves an internal name to a jclass. Returns NULL on lookup failure (FindClass threw). The returned
    // reference is a global ref owned by this cache; the caller must not delete it.
    jclass get(JNIEnv* env, const char* internal_name);

    // Drops every cached global ref. `env` may be null in tests; if non-null, calls DeleteGlobalRef.
    void reset(JNIEnv* env);

    size_t size() const noexcept { return cache_.size(); }

private:
    std::unordered_map<std::string, jclass> cache_;
};

// Walks the method's try-catch table for a handler that catches `thrown` at `throw_pc`. Returns -1 in
// `handler_pc` on no match. `thrown` may be null only in tests; otherwise each entry's catch_class_id is
// checked for assignability.
HandlerLookup find_handler(
    const TryCatchEntry* entries,
    int32_t entry_count,
    int32_t throw_pc,
    JNIEnv* env,
    jthrowable thrown,
    const char* const* catch_class_names,  // indexed by TryCatchEntry.catch_class_id
    JClassCache& jclass_cache);

}  // namespace hotswan
