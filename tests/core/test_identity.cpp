// Identity key (docs/PHASE5A_DESIGN.md Section 5): key pair, sign and verify,
// a changed message and a wrong key, the encrypted record in a vault under the
// right and a wrong VMK, a record that is not one, erase, arguments, names.
#include "test_support.h"

#include <cstdio>

namespace {

const std::string kVault = "identity_vault";
const std::string kRecord = kVault + "/identity.pvo";

bool all_zero(const uint8_t* p, size_t n) {
    for (size_t i = 0; i < n; ++i) {
        if (p[i] != 0) return false;
    }
    return true;
}

void sign_and_verify() {
    uint8_t pk[PV_IDENTITY_PUBLIC_BYTES], sk[PV_IDENTITY_SECRET_BYTES];
    CHECK_EQ(pv_identity_keypair(pk, sk), PV_OK);
    ts::Bytes msg = ts::det_bytes(1000);
    uint8_t sig[PV_IDENTITY_SIGNATURE_BYTES];
    CHECK_EQ(pv_identity_sign(sk, msg.data(), msg.size(), sig), PV_OK);
    CHECK_EQ(pv_identity_verify(pk, msg.data(), msg.size(), sig), PV_OK);

    // One changed byte in the message.
    ts::Bytes changed = msg;
    changed[500] ^= 0x01;
    CHECK_EQ(pv_identity_verify(pk, changed.data(), changed.size(), sig), PV_ERR_IDENTITY_VERIFY);
    // A shorter message.
    CHECK_EQ(pv_identity_verify(pk, msg.data(), msg.size() - 1, sig), PV_ERR_IDENTITY_VERIFY);
    // One changed byte in the signature.
    uint8_t bad_sig[PV_IDENTITY_SIGNATURE_BYTES];
    std::memcpy(bad_sig, sig, sizeof(sig));
    bad_sig[0] ^= 0x80;
    CHECK_EQ(pv_identity_verify(pk, msg.data(), msg.size(), bad_sig), PV_ERR_IDENTITY_VERIFY);
    // Another key pair.
    uint8_t pk2[PV_IDENTITY_PUBLIC_BYTES], sk2[PV_IDENTITY_SECRET_BYTES];
    CHECK_EQ(pv_identity_keypair(pk2, sk2), PV_OK);
    CHECK(std::memcmp(pk, pk2, sizeof(pk)) != 0);
    CHECK_EQ(pv_identity_verify(pk2, msg.data(), msg.size(), sig), PV_ERR_IDENTITY_VERIFY);

    // The empty message signs and verifies.
    uint8_t sig0[PV_IDENTITY_SIGNATURE_BYTES];
    CHECK_EQ(pv_identity_sign(sk, nullptr, 0, sig0), PV_OK);
    CHECK_EQ(pv_identity_verify(pk, nullptr, 0, sig0), PV_OK);
    CHECK_EQ(pv_identity_verify(pk, msg.data(), 1, sig0), PV_ERR_IDENTITY_VERIFY);
}

void stored_record() {
    ts::remove_tree(kVault);
    CHECK_EQ(pv_vault_create(kVault.c_str()), PV_OK);
    pv_vault* v = nullptr;
    CHECK_EQ(pv_vault_open(kVault.c_str(), ts::test_vmk(), PV_VMK_BYTES, &v), PV_OK);

    int present = -1;
    CHECK_EQ(pv_identity_exists(v, &present), PV_OK);
    CHECK_EQ(present, 0);
    uint8_t pk[PV_IDENTITY_PUBLIC_BYTES], sk[PV_IDENTITY_SECRET_BYTES];
    CHECK_EQ(pv_identity_load(v, pk, sk), PV_ERR_NOT_FOUND);

    // A stale partial from an interrupted store is replaced.
    ts::write_file(kRecord + ".partial", ts::Bytes(10, 0x11));
    CHECK_EQ(pv_identity_keypair(pk, sk), PV_OK);
    CHECK_EQ(pv_identity_store(v, pk, sk), PV_OK);
    CHECK(!ts::path_exists(kRecord + ".partial"));
    CHECK(ts::path_exists(kRecord));
    CHECK_EQ(pv_identity_exists(v, &present), PV_OK);
    CHECK_EQ(present, 1);
    // The record is a version 1 object and not under objects/.
    ts::Bytes file = ts::read_file(kRecord);
    ts::MemSource ms{&file};
    pv_source src = ms.as_source();
    pv_object_info info{};
    CHECK_EQ(pv_object_inspect(&src, &info), PV_OK);
    CHECK_EQ(info.format_version, 1);
    CHECK_EQ(info.chunk_size, PV_MIN_CHUNK_SIZE);
    std::vector<std::string> names;
    for (const auto& e : std::filesystem::directory_iterator(ts::u8path(kVault + "/objects"))) {
        names.push_back(e.path().filename().string());
    }
    CHECK(names.empty());

    // Load gives the same bytes.
    uint8_t pk2[PV_IDENTITY_PUBLIC_BYTES], sk2[PV_IDENTITY_SECRET_BYTES];
    CHECK_EQ(pv_identity_load(v, pk2, sk2), PV_OK);
    CHECK_EQ(std::memcmp(pk, pk2, sizeof(pk)), 0);
    CHECK_EQ(std::memcmp(sk, sk2, sizeof(sk)), 0);
    // A second store does not replace the key.
    uint8_t pk3[PV_IDENTITY_PUBLIC_BYTES], sk3[PV_IDENTITY_SECRET_BYTES];
    CHECK_EQ(pv_identity_keypair(pk3, sk3), PV_OK);
    CHECK_EQ(pv_identity_store(v, pk3, sk3), PV_ERR_DEST_EXISTS);
    CHECK_EQ(pv_identity_load(v, pk2, sk2), PV_OK);
    CHECK_EQ(std::memcmp(pk, pk2, sizeof(pk)), 0);
    pv_vault_close(v);

    // Under a wrong VMK the load fails and the buffers are zero.
    ts::Bytes other = ts::other_vmk();
    CHECK_EQ(pv_vault_open(kVault.c_str(), other.data(), other.size(), &v), PV_OK);
    std::memset(pk2, 0xaa, sizeof(pk2));
    std::memset(sk2, 0xaa, sizeof(sk2));
    int rc = pv_identity_load(v, pk2, sk2);
    CHECK(rc == PV_ERR_WRONG_VMK || rc == PV_ERR_AUTH_FAILED);
    CHECK(all_zero(pk2, sizeof(pk2)));
    CHECK(all_zero(sk2, sizeof(sk2)));
    pv_vault_close(v);

    // A plaintext that is not a record: wrong magic, wrong version, wrong
    // key type, too short, too long. Each is a valid object under the VMK.
    CHECK_EQ(pv_vault_open(kVault.c_str(), ts::test_vmk(), PV_VMK_BYTES, &v), PV_OK);
    ts::Bytes good(112, 0x22);
    std::memcpy(good.data(), "PVIDKEY1", 8);
    good[8] = 1; good[9] = 0; good[10] = 1; good[11] = 0;
    struct Case { const char* name; ts::Bytes plain; } cases[5];
    cases[0] = {"magic", good}; cases[0].plain[7] = '2';
    cases[1] = {"version", good}; cases[1].plain[8] = 2;
    cases[2] = {"key type", good}; cases[2].plain[10] = 2;
    cases[3] = {"short", ts::Bytes(good.begin(), good.begin() + 111)};
    cases[4] = {"long", good}; cases[4].plain.push_back(0);
    for (const Case& c : cases) {
        ts::write_file(kRecord, ts::encrypt_mem(ts::test_vmk(), c.plain, PV_MIN_CHUNK_SIZE));
        std::memset(pk2, 0xaa, sizeof(pk2));
        std::memset(sk2, 0xaa, sizeof(sk2));
        if (pv_identity_load(v, pk2, sk2) != PV_ERR_NOT_IDENTITY) {
            std::fprintf(stderr, "case %s: expected PV_ERR_NOT_IDENTITY\n", c.name);
            std::exit(1);
        }
        CHECK(all_zero(pk2, sizeof(pk2)));
        CHECK(all_zero(sk2, sizeof(sk2)));
    }
    // The well-formed plaintext loads.
    ts::write_file(kRecord, ts::encrypt_mem(ts::test_vmk(), good, PV_MIN_CHUNK_SIZE));
    CHECK_EQ(pv_identity_load(v, pk2, sk2), PV_OK);
    CHECK_EQ(pk2[0], 0x22);
    CHECK_EQ(sk2[63], 0x22);
    // A damaged ciphertext byte fails authentication.
    ts::Bytes damaged = ts::read_file(kRecord);
    damaged[damaged.size() - 1] ^= 0x01;
    ts::write_file(kRecord, damaged);
    CHECK_EQ(pv_identity_load(v, pk2, sk2), PV_ERR_AUTH_FAILED);
    CHECK(all_zero(sk2, sizeof(sk2)));
    pv_vault_close(v);

    // Erase removes the record and its partial with the rest.
    ts::write_file(kRecord + ".partial", ts::Bytes(10, 0x11));
    CHECK_EQ(pv_vault_destroy_files(kVault.c_str()), PV_OK);
    CHECK(!ts::path_exists(kRecord));
    CHECK(!ts::path_exists(kRecord + ".partial"));
    CHECK(!ts::path_exists(kVault));
}

void arguments() {
    uint8_t pk[PV_IDENTITY_PUBLIC_BYTES], sk[PV_IDENTITY_SECRET_BYTES], sig[PV_IDENTITY_SIGNATURE_BYTES];
    CHECK_EQ(pv_identity_keypair(nullptr, sk), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_identity_keypair(pk, nullptr), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_identity_keypair(pk, sk), PV_OK);
    CHECK_EQ(pv_identity_sign(nullptr, pk, 1, sig), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_identity_sign(sk, nullptr, 1, sig), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_identity_sign(sk, pk, 1, nullptr), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_identity_sign(sk, pk, 1, sig), PV_OK);
    CHECK_EQ(pv_identity_verify(nullptr, pk, 1, sig), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_identity_verify(pk, nullptr, 1, sig), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_identity_verify(pk, pk, 1, nullptr), PV_ERR_INVALID_ARGUMENT);
    int present = 0;
    CHECK_EQ(pv_identity_store(nullptr, pk, sk), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_identity_load(nullptr, pk, sk), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_identity_exists(nullptr, &present), PV_ERR_INVALID_ARGUMENT);

    ts::remove_tree(kVault);
    CHECK_EQ(pv_vault_create(kVault.c_str()), PV_OK);
    pv_vault* v = nullptr;
    CHECK_EQ(pv_vault_open(kVault.c_str(), ts::test_vmk(), PV_VMK_BYTES, &v), PV_OK);
    CHECK_EQ(pv_identity_store(v, nullptr, sk), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_identity_store(v, pk, nullptr), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_identity_load(v, nullptr, sk), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_identity_load(v, pk, nullptr), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_identity_exists(v, nullptr), PV_ERR_INVALID_ARGUMENT);
    pv_vault_close(v);
    ts::remove_tree(kVault);

    CHECK_EQ(std::string(pv_error_name(PV_ERR_IDENTITY_VERIFY)), "PV_ERR_IDENTITY_VERIFY");
    CHECK_EQ(std::string(pv_error_name(PV_ERR_NOT_IDENTITY)), "PV_ERR_NOT_IDENTITY");
}

}  // namespace

int main() {
    CHECK_EQ(pv_init(), PV_OK);
    sign_and_verify();
    stored_record();
    arguments();
    std::printf("identity ok\n");
    return 0;
}
