// Named encrypted records beside vault.key (docs/PHASE5C1_DESIGN.md
// Section 9): the share record and whatever a later phase adds. Same object
// format and same path rules as the identity record; the plaintext is the
// caller's bytes, length checked against a cap.
#include "fs.h"
#include "vault_internal.h"

namespace pv {

// Declared in object.cpp.
int object_encrypt(const uint8_t* vmk, pv_source* src, pv_sink* dst, uint32_t chunk_size,
                   const uint8_t* object_id);
int object_decrypt(const uint8_t* vmk, pv_source* src, pv_sink* dst,
                   const uint8_t* expected_object_id, uint64_t* plaintext_len_out);

namespace {

constexpr const char* kSuffix = ".pvo";
constexpr const char* kPartialSuffix = ".pvo.partial";
constexpr const char* kIdentityName = "identity";

bool valid_vault(const pv_vault* v) {
    return v != nullptr && v->vmk != nullptr;
}

// 1 to 32 of a-z, 0-9, underscore; never the identity record.
bool valid_name(const char* name) {
    if (!name || !*name) {
        return false;
    }
    size_t n = std::strlen(name);
    if (n > PV_RECORD_NAME_MAX) {
        return false;
    }
    for (size_t i = 0; i < n; ++i) {
        char c = name[i];
        bool ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
        if (!ok) {
            return false;
        }
    }
    return std::strcmp(name, kIdentityName) != 0;
}

// Collects the plaintext up to cap and counts every byte.
struct RecordSink {
    uint8_t* buf;
    size_t cap;
    size_t written;
};

int record_write(void* ctx, const uint8_t* p, size_t n) {
    RecordSink* s = static_cast<RecordSink*>(ctx);
    size_t room = s->cap > s->written ? s->cap - s->written : 0;
    size_t take = n < room ? n : room;
    if (take > 0) {
        std::memcpy(s->buf + s->written, p, take);
    }
    s->written += n;
    return 0;
}

int remove_if_present(const std::string& path) {
    int rc = fs::remove_file(path);
    return rc == PV_ERR_NOT_FOUND ? PV_OK : rc;
}

int store(pv_vault* v, const char* name, const uint8_t* data, size_t len) {
    std::string final_path = fs::join(v->dir, std::string(name) + kSuffix);
    std::string partial_path = fs::join(v->dir, std::string(name) + kPartialSuffix);
    int rc = remove_if_present(partial_path);
    if (rc != PV_OK) {
        return rc;
    }
    const uint8_t* parts[1] = {data};
    size_t lens[1] = {len};
    pv_source src{};
    rc = pv_source_memory_new(parts, lens, 1, &src);
    if (rc != PV_OK) {
        return rc;
    }
    pv_sink sink{};
    rc = pv_file_sink_create(partial_path.c_str(), &sink);
    if (rc != PV_OK) {
        pv_source_memory_free(&src);
        return rc;
    }
    rc = object_encrypt(v->vmk, &src, &sink, PV_MIN_CHUNK_SIZE, nullptr);
    pv_source_memory_free(&src);
    if (rc != PV_OK) {
        pv_file_sink_abort(&sink);
        return rc;
    }
    rc = pv_file_sink_commit(&sink);
    if (rc != PV_OK) {
        fs::remove_file(partial_path);
        return rc;
    }
    rc = fs::rename_replace(partial_path, final_path);
    if (rc != PV_OK) {
        fs::remove_file(partial_path);
        return rc;
    }
    return PV_OK;
}

int load(pv_vault* v, const char* name, uint8_t* buf, size_t cap, size_t* len_out) {
    std::string path = fs::join(v->dir, std::string(name) + kSuffix);
    pv_source src{};
    int rc = pv_file_source_open(path.c_str(), &src);
    if (rc != PV_OK) {
        return rc;
    }
    RecordSink state{buf, cap, 0};
    pv_sink sink{&state, record_write};
    uint64_t len = 0;
    rc = object_decrypt(v->vmk, &src, &sink, nullptr, &len);
    pv_file_source_close(&src);
    if (rc != PV_OK) {
        if (cap > 0) {
            sodium_memzero(buf, cap);
        }
        return rc;
    }
    *len_out = state.written;
    if (state.written > cap) {
        if (cap > 0) {
            sodium_memzero(buf, cap);
        }
        return PV_ERR_BUFFER_TOO_SMALL;
    }
    return PV_OK;
}

}  // namespace
}  // namespace pv

extern "C" {

int pv_vault_record_store(pv_vault* v, const char* name, const uint8_t* data, size_t len) {
    int rc = pv::ensure_init();
    if (rc != PV_OK) {
        return rc;
    }
    if (!pv::valid_vault(v) || !pv::valid_name(name) || (!data && len > 0) || len > PV_RECORD_MAX_BYTES) {
        return PV_ERR_INVALID_ARGUMENT;
    }
    try {
        return pv::store(v, name, data, len);
    } catch (const std::bad_alloc&) {
        return PV_ERR_OUT_OF_MEMORY;
    } catch (...) {
        return PV_ERR_INTERNAL;
    }
}

int pv_vault_record_load(pv_vault* v, const char* name, uint8_t* buf, size_t cap, size_t* len_out) {
    int rc = pv::ensure_init();
    if (rc != PV_OK) {
        return rc;
    }
    if (!pv::valid_vault(v) || !pv::valid_name(name) || (!buf && cap > 0) || !len_out) {
        return PV_ERR_INVALID_ARGUMENT;
    }
    *len_out = 0;
    try {
        return pv::load(v, name, buf, cap, len_out);
    } catch (const std::bad_alloc&) {
        return PV_ERR_OUT_OF_MEMORY;
    } catch (...) {
        return PV_ERR_INTERNAL;
    }
}

int pv_vault_record_remove(pv_vault* v, const char* name) {
    int rc = pv::ensure_init();
    if (rc != PV_OK) {
        return rc;
    }
    if (!pv::valid_vault(v) || !pv::valid_name(name)) {
        return PV_ERR_INVALID_ARGUMENT;
    }
    try {
        rc = pv::remove_if_present(pv::fs::join(v->dir, std::string(name) + pv::kPartialSuffix));
        if (rc != PV_OK) {
            return rc;
        }
        return pv::remove_if_present(pv::fs::join(v->dir, std::string(name) + pv::kSuffix));
    } catch (const std::bad_alloc&) {
        return PV_ERR_OUT_OF_MEMORY;
    } catch (...) {
        return PV_ERR_INTERNAL;
    }
}

}  // extern "C"
