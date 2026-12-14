// JNI bridge: com.expressive.keyboard.RimeNative <-> librime (statically linked).
//
// Threading: every entry point is called from ONE thread (the Kotlin "rime-engine"
// executor); librime sessions are not re-entrant.
//
// Strings: librime speaks standard UTF-8 and rime-ice emits 4-byte emoji candidates.
// JNI NewStringUTF() expects *modified* UTF-8 and aborts ART on 4-byte sequences, so
// every string handed to Java is decoded to UTF-16 here and created with NewString().
// Incoming Java strings are encoded from UTF-16 (GetStringChars), never through
// GetStringUTFChars (modified UTF-8 would mangle supplementary characters).

#include <jni.h>
#include <android/log.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>

#include "rime_api.h"

#define RIME_TAG "RimeJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, RIME_TAG, __VA_ARGS__)

namespace {

RimeApi* api() {
    static RimeApi* a = rime_get_api();
    return a;
}

// librime may keep the traits' char pointers: keep the storage alive for the whole process.
std::string g_shared_dir;
std::string g_user_dir;
std::string g_app_name;
std::string g_app_version;
std::string g_log_dir;
const char* g_modules[] = {"default", "lua", "octagram", "predict", nullptr};
bool g_setup_done = false;  // rime setup (glog init) must run only once per process
bool g_initialized = false;

enum : int { kDeployNone = 0, kDeployStart = 1, kDeploySuccess = 2, kDeployFailure = 3 };
std::atomic<int> g_deploy_state{kDeployNone};

void onNotification(void*, RimeSessionId, const char* type, const char* value) {
    if (type == nullptr || value == nullptr || std::strcmp(type, "deploy") != 0) return;
    if (std::strcmp(value, "start") == 0) g_deploy_state = kDeployStart;
    else if (std::strcmp(value, "success") == 0) g_deploy_state = kDeploySuccess;
    else if (std::strcmp(value, "failure") == 0) g_deploy_state = kDeployFailure;
    LOGI("deploy: %s", value);
}

// ------------------------------------------------------------------ UTF-8 <-> UTF-16

/** Standard UTF-8 -> UTF-16. Malformed, overlong and surrogate sequences become U+FFFD. */
std::u16string utf8ToUtf16(const char* s, size_t n) {
    static const uint32_t kMin[] = {0, 0, 0x80, 0x800, 0x10000};
    std::u16string out;
    out.reserve(n);
    const auto* p = reinterpret_cast<const unsigned char*>(s);
    size_t i = 0;
    while (i < n) {
        const unsigned char c = p[i];
        uint32_t cp;
        size_t len;
        if (c < 0x80) { cp = c; len = 1; }
        else if ((c & 0xE0) == 0xC0) { cp = c & 0x1F; len = 2; }
        else if ((c & 0xF0) == 0xE0) { cp = c & 0x0F; len = 3; }
        else if ((c & 0xF8) == 0xF0) { cp = c & 0x07; len = 4; }
        else { out.push_back(0xFFFD); ++i; continue; }
        if (i + len > n) { out.push_back(0xFFFD); break; }
        bool ok = true;
        for (size_t k = 1; k < len; ++k) {
            const unsigned char cc = p[i + k];
            if ((cc & 0xC0) != 0x80) { ok = false; break; }
            cp = (cp << 6) | (cc & 0x3F);
        }
        if (!ok) { out.push_back(0xFFFD); ++i; continue; }
        if (cp < kMin[len] || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
            out.push_back(0xFFFD);
        } else if (cp >= 0x10000) {
            cp -= 0x10000;
            out.push_back(static_cast<char16_t>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<char16_t>(0xDC00 + (cp & 0x3FF)));
        } else {
            out.push_back(static_cast<char16_t>(cp));
        }
        i += len;
    }
    return out;
}

/** UTF-16 -> standard UTF-8. Lone surrogates become U+FFFD. */
std::string utf16ToUtf8(const jchar* s, size_t n) {
    std::string out;
    out.reserve(n * 3);
    for (size_t i = 0; i < n; ++i) {
        uint32_t cp = s[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < n && s[i + 1] >= 0xDC00 && s[i + 1] <= 0xDFFF) {
            cp = 0x10000 + ((cp - 0xD800) << 10) + (s[i + 1] - 0xDC00);
            ++i;
        } else if (cp >= 0xD800 && cp <= 0xDFFF) {
            cp = 0xFFFD;
        }
        if (cp < 0x80) {
            out.push_back(static_cast<char>(cp));
        } else if (cp < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }
    return out;
}

std::string fromJava(JNIEnv* env, jstring s) {
    if (s == nullptr) return {};
    const jsize len = env->GetStringLength(s);
    const jchar* chars = env->GetStringChars(s, nullptr);
    if (chars == nullptr) return {};
    std::string out = utf16ToUtf8(chars, static_cast<size_t>(len));
    env->ReleaseStringChars(s, chars);
    return out;
}

jstring toJava(JNIEnv* env, const char* utf8, size_t n) {
    const std::u16string u16 = utf8 != nullptr ? utf8ToUtf16(utf8, n) : std::u16string();
    return env->NewString(reinterpret_cast<const jchar*>(u16.data()), static_cast<jsize>(u16.size()));
}

jstring toJava(JNIEnv* env, const char* utf8) { return toJava(env, utf8, utf8 != nullptr ? std::strlen(utf8) : 0); }

jstring toJava(JNIEnv* env, const std::string& utf8) { return toJava(env, utf8.data(), utf8.size()); }

/** UTF-16 code units in the first `bytes` bytes of a UTF-8 string (Rime offsets are byte offsets). */
int utf16Offset(const char* s, int bytes) {
    if (s == nullptr || bytes <= 0) return 0;
    const size_t n = std::strlen(s);
    const size_t b = static_cast<size_t>(bytes) < n ? static_cast<size_t>(bytes) : n;
    return static_cast<int>(utf8ToUtf16(s, b).size());
}

/** JSON string literal. Non-ASCII stays raw UTF-8: the whole document goes through utf8ToUtf16. */
void appendJsonString(std::string& out, const char* s) {
    out.push_back('"');
    for (const char* p = s; p != nullptr && *p; ++p) {
        const unsigned char c = static_cast<unsigned char>(*p);
        char e = 0;
        switch (c) {
            case '"': e = '"'; break;
            case '\\': e = '\\'; break;
            case '\n': e = 'n'; break;
            case '\r': e = 'r'; break;
            case '\t': e = 't'; break;
            case '\b': e = 'b'; break;
            case '\f': e = 'f'; break;
            default: break;
        }
        if (e != 0) {
            out.push_back('\\');
            out.push_back(e);
        } else if (c < 0x20) {
            char buf[8];
            std::snprintf(buf, sizeof(buf), "\\u%04x", c);
            out += buf;
        } else {
            out.push_back(static_cast<char>(c));
        }
    }
    out.push_back('"');
}

/** Appends `,"key":` (or `"key":` for the first member). */
void appendKey(std::string& out, const char* key, bool first = false) {
    if (!first) out.push_back(',');
    appendJsonString(out, key);
    out.push_back(':');
}

RimeSessionId sid(jlong id) { return static_cast<RimeSessionId>(id); }

bool sessionOk(jlong id) { return g_initialized && id != 0 && api()->find_session(sid(id)); }

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_expressive_keyboard_RimeNative_nativeSetup(JNIEnv* env, jclass, jstring sharedDir, jstring userDir,
                                                    jstring appName, jstring appVersion) {
    RimeApi* a = api();
    if (a == nullptr) return JNI_FALSE;
    if (g_initialized) return JNI_TRUE;
    g_shared_dir = fromJava(env, sharedDir);
    g_user_dir = fromJava(env, userDir);
    g_app_name = fromJava(env, appName);
    g_app_version = fromJava(env, appVersion);
    g_log_dir.clear();  // empty = stderr only: no glog files in the app sandbox
    if (g_app_name.empty()) g_app_name = "rime.expressive";

    RIME_STRUCT(RimeTraits, traits);
    traits.shared_data_dir = g_shared_dir.c_str();
    traits.user_data_dir = g_user_dir.c_str();
    traits.distribution_name = "Expressive Keyboard";
    traits.distribution_code_name = "expressive-rime";
    traits.distribution_version = g_app_version.c_str();
    traits.app_name = g_app_name.c_str();
    traits.modules = g_modules;
    traits.min_log_level = 1;  // WARNING
    traits.log_dir = g_log_dir.c_str();

    if (!g_setup_done) {
        a->setup(&traits);
        a->set_notification_handler(onNotification, nullptr);
        g_setup_done = true;
    }
    a->initialize(&traits);
    g_initialized = true;
    LOGI("librime %s initialized", a->get_version != nullptr ? a->get_version() : "?");
    // static registration of plugins can be dropped by the linker: report it loudly instead of failing silently
    for (const char* m : {"core", "dict", "gears", "levers", "lua", "octagram", "predict"}) {
        if (a->find_module(m) == nullptr) __android_log_print(ANDROID_LOG_WARN, RIME_TAG, "module not registered: %s", m);
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_expressive_keyboard_RimeNative_nativeDeploy(JNIEnv*, jclass, jboolean fullCheck) {
    if (!g_initialized) return JNI_FALSE;
    RimeApi* a = api();
    g_deploy_state = kDeployNone;
    if (a->start_maintenance(fullCheck ? True : False)) a->join_maintenance_thread();
    // no deploy notification at all means nothing had to be rebuilt: that is a success too
    return g_deploy_state.load() == kDeployFailure ? JNI_FALSE : JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_expressive_keyboard_RimeNative_nativeSyncUserData(JNIEnv*, jclass) {
    if (!g_initialized) return JNI_FALSE;
    RimeApi* a = api();
    g_deploy_state = kDeployNone;
    const bool started = a->sync_user_data() != False;
    if (started) a->join_maintenance_thread();
    return started && g_deploy_state.load() != kDeployFailure ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_expressive_keyboard_RimeNative_nativeFinalize(JNIEnv*, jclass) {
    if (!g_initialized) return;
    api()->cleanup_all_sessions();
    api()->finalize();
    g_initialized = false;
}

JNIEXPORT jlong JNICALL
Java_com_expressive_keyboard_RimeNative_nativeCreateSession(JNIEnv*, jclass) {
    if (!g_initialized) return 0;
    return static_cast<jlong>(api()->create_session());
}

JNIEXPORT void JNICALL
Java_com_expressive_keyboard_RimeNative_nativeDestroySession(JNIEnv*, jclass, jlong session) {
    if (!g_initialized || session == 0) return;
    api()->destroy_session(sid(session));
}

JNIEXPORT jboolean JNICALL
Java_com_expressive_keyboard_RimeNative_nativeFindSession(JNIEnv*, jclass, jlong session) {
    return sessionOk(session) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_expressive_keyboard_RimeNative_nativeProcessKey(JNIEnv*, jclass, jlong session, jint keycode, jint mask) {
    if (!sessionOk(session)) return JNI_FALSE;
    return api()->process_key(sid(session), keycode, mask) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_expressive_keyboard_RimeNative_nativeClearComposition(JNIEnv*, jclass, jlong session) {
    if (!sessionOk(session)) return;
    api()->clear_composition(sid(session));
}

JNIEXPORT jboolean JNICALL
Java_com_expressive_keyboard_RimeNative_nativeCommitComposition(JNIEnv*, jclass, jlong session) {
    if (!sessionOk(session)) return JNI_FALSE;
    return api()->commit_composition(sid(session)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_expressive_keyboard_RimeNative_nativeGetCommitText(JNIEnv* env, jclass, jlong session) {
    if (!sessionOk(session)) return nullptr;
    RIME_STRUCT(RimeCommit, commit);
    if (!api()->get_commit(sid(session), &commit)) return nullptr;
    jstring result = commit.text != nullptr ? toJava(env, commit.text) : nullptr;
    api()->free_commit(&commit);
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_expressive_keyboard_RimeNative_nativeGetContextJson(JNIEnv* env, jclass, jlong session, jint maxCandidates) {
    if (!sessionOk(session)) return nullptr;
    RimeApi* a = api();
    const RimeSessionId s = sid(session);
    std::string json;
    json.reserve(2048);
    json.push_back('{');

    RIME_STRUCT(RimeContext, ctx);
    if (!a->get_context(s, &ctx)) return nullptr;
    const RimeComposition& comp = ctx.composition;
    const char* preedit = comp.preedit;
    appendKey(json, "preedit", true);
    appendJsonString(json, preedit);
    appendKey(json, "commitTextPreview");
    if (RIME_STRUCT_HAS_MEMBER(ctx, ctx.commit_text_preview) && ctx.commit_text_preview != nullptr) {
        appendJsonString(json, ctx.commit_text_preview);
    } else {
        json += "null";
    }
    appendKey(json, "selStart");
    json += std::to_string(utf16Offset(preedit, comp.sel_start));
    appendKey(json, "selEnd");
    json += std::to_string(utf16Offset(preedit, comp.sel_end));
    appendKey(json, "cursorPos");
    json += std::to_string(utf16Offset(preedit, comp.cursor_pos));
    appendKey(json, "isComposing");
    json += comp.length > 0 ? "true" : "false";
    appendKey(json, "highlighted");
    json += std::to_string(ctx.menu.page_no * ctx.menu.page_size + ctx.menu.highlighted_candidate_index);
    a->free_context(&ctx);

    appendKey(json, "input");
    appendJsonString(json, a->get_input != nullptr ? a->get_input(s) : nullptr);

    appendKey(json, "candidates");
    json.push_back('[');
    int count = 0;
    if (maxCandidates > 0) {
        RimeCandidateListIterator it;
        std::memset(&it, 0, sizeof(it));
        if (a->candidate_list_begin(s, &it)) {
            while (count < maxCandidates && a->candidate_list_next(&it)) {
                if (count > 0) json.push_back(',');
                json.push_back('{');
                appendKey(json, "text", true);
                appendJsonString(json, it.candidate.text);
                appendKey(json, "comment");
                appendJsonString(json, it.candidate.comment);
                json.push_back('}');
                ++count;
            }
            a->candidate_list_end(&it);
        }
    }
    json += "]}";
    return toJava(env, json);
}

JNIEXPORT jboolean JNICALL
Java_com_expressive_keyboard_RimeNative_nativeSelectCandidate(JNIEnv*, jclass, jlong session, jint index) {
    if (!sessionOk(session) || index < 0) return JNI_FALSE;
    return api()->select_candidate(sid(session), static_cast<size_t>(index)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_expressive_keyboard_RimeNative_nativeDeleteCandidate(JNIEnv*, jclass, jlong session, jint index) {
    if (!sessionOk(session) || index < 0) return JNI_FALSE;
    RimeApi* a = api();
    if (!RIME_API_AVAILABLE(a, delete_candidate)) return JNI_FALSE;
    return a->delete_candidate(sid(session), static_cast<size_t>(index)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jobjectArray JNICALL
Java_com_expressive_keyboard_RimeNative_nativeGetSchemaList(JNIEnv* env, jclass) {
    jclass stringClass = env->FindClass("java/lang/String");
    if (!g_initialized) return env->NewObjectArray(0, stringClass, nullptr);
    RimeSchemaList list;
    std::memset(&list, 0, sizeof(list));
    if (!api()->get_schema_list(&list)) return env->NewObjectArray(0, stringClass, nullptr);
    jobjectArray out = env->NewObjectArray(static_cast<jsize>(list.size), stringClass, nullptr);
    for (size_t i = 0; out != nullptr && i < list.size; ++i) {
        std::string pair = list.list[i].schema_id != nullptr ? list.list[i].schema_id : "";
        pair.push_back('\t');
        pair += list.list[i].name != nullptr ? list.list[i].name : "";
        jstring js = toJava(env, pair);
        env->SetObjectArrayElement(out, static_cast<jsize>(i), js);
        env->DeleteLocalRef(js);
    }
    api()->free_schema_list(&list);
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_expressive_keyboard_RimeNative_nativeGetCurrentSchema(JNIEnv* env, jclass, jlong session) {
    if (!sessionOk(session)) return nullptr;
    char buf[256] = {0};
    if (!api()->get_current_schema(sid(session), buf, sizeof(buf))) return nullptr;
    return toJava(env, buf);
}

JNIEXPORT jboolean JNICALL
Java_com_expressive_keyboard_RimeNative_nativeSelectSchema(JNIEnv* env, jclass, jlong session, jstring schemaId) {
    if (!sessionOk(session)) return JNI_FALSE;
    const std::string id = fromJava(env, schemaId);
    if (id.empty()) return JNI_FALSE;
    return api()->select_schema(sid(session), id.c_str()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_expressive_keyboard_RimeNative_nativeSetOption(JNIEnv* env, jclass, jlong session, jstring option,
                                                        jboolean value) {
    if (!sessionOk(session)) return;
    const std::string name = fromJava(env, option);
    if (name.empty()) return;
    api()->set_option(sid(session), name.c_str(), value ? True : False);
}

JNIEXPORT jboolean JNICALL
Java_com_expressive_keyboard_RimeNative_nativeGetOption(JNIEnv* env, jclass, jlong session, jstring option) {
    if (!sessionOk(session)) return JNI_FALSE;
    const std::string name = fromJava(env, option);
    if (name.empty()) return JNI_FALSE;
    return api()->get_option(sid(session), name.c_str()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_expressive_keyboard_RimeNative_nativeGetVersion(JNIEnv* env, jclass) {
    RimeApi* a = api();
    return toJava(env, a != nullptr && a->get_version != nullptr ? a->get_version() : "");
}

}  // extern "C"
