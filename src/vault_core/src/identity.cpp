// Device identity key (docs/PHASE5A_DESIGN.md Section 5): Ed25519 key pair,
// detached signatures, and the encrypted record beside vault.key.
#include "fs.h"
#include "vault_internal.h"

namespace pv {

// Declared in object.cpp.
int object_encrypt(const uint8_t* vmk, pv_source* src, pv_sink* dst, uint32_t chunk_size,
                   const uint8_t* object_id);
int object_decrypt(const uint8_t* vmk, pv_source* src, pv_sink* dst,
                   const uint8_t* expected_object_id, uint64_t* plaintext_len_out);

namespace {

static_assert(PV_IDENTITY_PUBLIC_BYTES == crypto_sign_PUBLICKEYBYTES, "public key size");
static_assert(PV_IDENTITY_SECRET_BYTES == crypto_sign_SECRETKEYBYTES, "secret key size");
static_assert(PV_IDENTITY_SIGNATURE_BYTES == crypto_sign_BYTES, "signature size");

constexpr char kMagic[8] = {'P', 'V', 'I', 'D', 'K', 'E', 'Y', '1'};
constexpr size_t kHeaderBytes = 16;
constexpr uint16_t kVersion = 1;
constexpr uint16_t kKeyTypeEd25519 = 1;
constexpr size_t kRecordBytes = kHeaderBytes + PV_IDENTITY_PUBLIC_BYTES + PV_IDENTITY_SECRET_BYTES;

bool valid_vault(const pv_vault* v) {
    return v != nullptr && v->vmk != nullptr;
}

// Collects the decrypted record. More bytes than a record holds means it is
// not a record; the extra bytes are dropped and the length tells.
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

int store(pv_vault* v, const uint8_t* public_key, const uint8_t* secret) {
    std::string final_path = fs::join(v->dir, kIdentityFileName);
    std::string partial_path = fs::join(v->dir, kIdentityPartialName);
    bool present = false;
    int rc = fs::exists(final_path, &present);
    if (rc != PV_OK) {
        return rc;
    }
    if (present) {
        return PV_ERR_DEST_EXISTS;
    }
    rc = remove_if_present(partial_path);
    if (rc != PV_OK) {
        return rc;
    }

    WipedBuffer plain(kRecordBytes);
    uint8_t* p = plain.data();
    std::memcpy(p, kMagic, sizeof(kMagic));
    put_u16(p + 8, kVersion);
    put_u16(p + 10, kKeyTypeEd25519);
    put_u32(p + 12, 0);
    std::memcpy(p + kHeaderBytes, public_key, PV_IDENTITY_PUBLIC_BYTES);
    std::memcpy(p + kHeaderBytes + PV_IDENTITY_PUBLIC_BYTES, secret, PV_IDENTITY_SECRET_BYTES);

    const uint8_t* parts[1] = {p};
    size_t lens[1] = {kRecordBytes};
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
    rc = fs::rename_no_replace(partial_path, final_path);
    if (rc != PV_OK) {
        fs::remove_file(partial_path);
        return rc;
    }
    return PV_OK;
}

int load(pv_vault* v, uint8_t* public_out, uint8_t* secret_out) {
    std::string path = fs::join(v->dir, kIdentityFileName);
    pv_source src{};
    int rc = pv_file_source_open(path.c_str(), &src);
    if (rc != PV_OK) {
        return rc;
    }
    WipedBuffer plain(kRecordBytes);
    RecordSink state{plain.data(), kRecordBytes, 0};
    pv_sink sink{&state, record_write};
    uint64_t len = 0;
    rc = object_decrypt(v->vmk, &src, &sink, nullptr, &len);
    pv_file_source_close(&src);
    if (rc != PV_OK) {
        return rc;
    }
    const uint8_t* p = plain.data();
    if (len != kRecordBytes || state.written != kRecordBytes || std::memcmp(p, kMagic, sizeof(kMagic)) != 0 ||
        get_u16(p + 8) != kVersion || get_u16(p + 10) != kKeyTypeEd25519) {
        return PV_ERR_NOT_IDENTITY;
    }
    std::memcpy(public_out, p + kHeaderBytes, PV_IDENTITY_PUBLIC_BYTES);
    std::memcpy(secret_out, p + kHeaderBytes + PV_IDENTITY_PUBLIC_BYTES, PV_IDENTITY_SECRET_BYTES);
    return PV_OK;
}

}  // namespace
}  // namespace pv

extern "C" {

int pv_identity_keypair(uint8_t* public_out, uint8_t* secret_out) {
    int rc = pv::ensure_init();
    if (rc != PV_OK) {
        return rc;
    }
    if (!public_out || !secret_out) {
        return PV_ERR_INVALID_ARGUMENT;
    }
    if (crypto_sign_keypair(public_out, secret_out) != 0) {
        return PV_ERR_INTERNAL;
    }
    return PV_OK;
}

int pv_identity_sign(const uint8_t* secret, const uint8_t* msg, size_t len, uint8_t* sig_out) {
    int rc = pv::ensure_init();
    if (rc != PV_OK) {
        return rc;
    }
    if (!secret || !sig_out || (!msg && len > 0)) {
        return PV_ERR_INVALID_ARGUMENT;
    }
    if (crypto_sign_detached(sig_out, nullptr, msg, len, secret) != 0) {
        return PV_ERR_INTERNAL;
    }
    return PV_OK;
}

int pv_identity_verify(const uint8_t* public_key, const uint8_t* msg, size_t len, const uint8_t* sig) {
    int rc = pv::ensure_init();
    if (rc != PV_OK) {
        return rc;
    }
    if (!public_key || !sig || (!msg && len > 0)) {
        return PV_ERR_INVALID_ARGUMENT;
    }
    if (crypto_sign_verify_detached(sig, msg, len, public_key) != 0) {
        return PV_ERR_IDENTITY_VERIFY;
    }
    return PV_OK;
}

int pv_identity_store(pv_vault* v, const uint8_t* public_key, const uint8_t* secret) {
    int rc = pv::ensure_init();
    if (rc != PV_OK) {
        return rc;
    }
    if (!pv::valid_vault(v) || !public_key || !secret) {
        return PV_ERR_INVALID_ARGUMENT;
    }
    try {
        return pv::store(v, public_key, secret);
    } catch (const std::bad_alloc&) {
        return PV_ERR_OUT_OF_MEMORY;
    } catch (...) {
        return PV_ERR_INTERNAL;
    }
}

int pv_identity_load(pv_vault* v, uint8_t* public_out, uint8_t* secret_out) {
    int rc = pv::ensure_init();
    if (rc != PV_OK) {
        return rc;
    }
    if (!pv::valid_vault(v) || !public_out || !secret_out) {
        return PV_ERR_INVALID_ARGUMENT;
    }
    try {
        rc = pv::load(v, public_out, secret_out);
    } catch (const std::bad_alloc&) {
        rc = PV_ERR_OUT_OF_MEMORY;
    } catch (...) {
        rc = PV_ERR_INTERNAL;
    }
    if (rc != PV_OK) {
        sodium_memzero(public_out, PV_IDENTITY_PUBLIC_BYTES);
        sodium_memzero(secret_out, PV_IDENTITY_SECRET_BYTES);
    }
    return rc;
}

int pv_identity_exists(pv_vault* v, int* out_exists) {
    int rc = pv::ensure_init();
    if (rc != PV_OK) {
        return rc;
    }
    if (!pv::valid_vault(v) || !out_exists) {
        return PV_ERR_INVALID_ARGUMENT;
    }
    try {
        bool present = false;
        rc = pv::fs::exists(pv::fs::join(v->dir, pv::kIdentityFileName), &present);
        *out_exists = present ? 1 : 0;
        return rc;
    } catch (const std::bad_alloc&) {
        return PV_ERR_OUT_OF_MEMORY;
    } catch (...) {
        return PV_ERR_INTERNAL;
    }
}

}  // extern "C"
