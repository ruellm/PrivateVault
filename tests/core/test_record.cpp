// Named records (docs/PHASE5C1_DESIGN.md Section 9): store, load, replace,
// a buffer too small, remove, the wrong VMK, erase, names and arguments.
#include "test_support.h"

#include <cstdio>

namespace {

const std::string kVault = "record_vault";
const std::string kRecord = kVault + "/shares.pvo";

bool all_zero(const uint8_t* p, size_t n) {
    for (size_t i = 0; i < n; ++i) {
        if (p[i] != 0) return false;
    }
    return true;
}

void store_load_replace_remove() {
    ts::remove_tree(kVault);
    CHECK_EQ(pv_vault_create(kVault.c_str()), PV_OK);
    pv_vault* v = nullptr;
    CHECK_EQ(pv_vault_open(kVault.c_str(), ts::test_vmk(), PV_VMK_BYTES, &v), PV_OK);

    uint8_t buf[256];
    size_t len = 99;
    CHECK_EQ(pv_vault_record_load(v, "shares", buf, sizeof(buf), &len), PV_ERR_NOT_FOUND);
    CHECK_EQ(len, 0u);
    // Remove of a missing record is fine.
    CHECK_EQ(pv_vault_record_remove(v, "shares"), PV_OK);

    // A stale partial is replaced by the store.
    ts::write_file(kRecord + ".partial", ts::Bytes(10, 0x11));
    ts::Bytes first = ts::det_bytes(200);
    CHECK_EQ(pv_vault_record_store(v, "shares", first.data(), first.size()), PV_OK);
    CHECK(!ts::path_exists(kRecord + ".partial"));
    CHECK(ts::path_exists(kRecord));
    // A version 1 object beside the key file, not under objects/.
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

    std::memset(buf, 0xaa, sizeof(buf));
    CHECK_EQ(pv_vault_record_load(v, "shares", buf, sizeof(buf), &len), PV_OK);
    CHECK_EQ(len, first.size());
    CHECK_EQ(std::memcmp(buf, first.data(), first.size()), 0);

    // A cap below the length: the length is reported, the buffer is zero.
    std::memset(buf, 0xaa, sizeof(buf));
    CHECK_EQ(pv_vault_record_load(v, "shares", buf, 100, &len), PV_ERR_BUFFER_TOO_SMALL);
    CHECK_EQ(len, first.size());
    CHECK(all_zero(buf, 100));
    // A cap of exactly the length loads.
    CHECK_EQ(pv_vault_record_load(v, "shares", buf, first.size(), &len), PV_OK);
    CHECK_EQ(len, first.size());

    // Replace with a longer record, then with an empty one.
    ts::Bytes second = ts::det_bytes(250);
    CHECK_EQ(pv_vault_record_store(v, "shares", second.data(), second.size()), PV_OK);
    CHECK(!ts::path_exists(kRecord + ".partial"));
    CHECK_EQ(pv_vault_record_load(v, "shares", buf, sizeof(buf), &len), PV_OK);
    CHECK_EQ(len, second.size());
    CHECK_EQ(std::memcmp(buf, second.data(), second.size()), 0);
    CHECK_EQ(pv_vault_record_store(v, "shares", nullptr, 0), PV_OK);
    CHECK_EQ(pv_vault_record_load(v, "shares", buf, sizeof(buf), &len), PV_OK);
    CHECK_EQ(len, 0u);
    CHECK_EQ(pv_vault_record_load(v, "shares", nullptr, 0, &len), PV_OK);

    // Two records side by side; the identity record is untouched.
    ts::Bytes other = ts::det_bytes(40);
    CHECK_EQ(pv_vault_record_store(v, "other_1", other.data(), other.size()), PV_OK);
    CHECK(ts::path_exists(kVault + "/other_1.pvo"));
    CHECK_EQ(pv_vault_record_load(v, "other_1", buf, sizeof(buf), &len), PV_OK);
    CHECK_EQ(len, other.size());
    int present = -1;
    CHECK_EQ(pv_identity_exists(v, &present), PV_OK);
    CHECK_EQ(present, 0);

    // Remove deletes the file and a partial.
    ts::write_file(kRecord + ".partial", ts::Bytes(10, 0x11));
    CHECK_EQ(pv_vault_record_remove(v, "shares"), PV_OK);
    CHECK(!ts::path_exists(kRecord));
    CHECK(!ts::path_exists(kRecord + ".partial"));
    CHECK_EQ(pv_vault_record_load(v, "shares", buf, sizeof(buf), &len), PV_ERR_NOT_FOUND);
    CHECK_EQ(pv_vault_record_store(v, "shares", first.data(), first.size()), PV_OK);
    pv_vault_close(v);

    // Under a wrong VMK the load fails and the buffer is zero.
    ts::Bytes wrong = ts::other_vmk();
    CHECK_EQ(pv_vault_open(kVault.c_str(), wrong.data(), wrong.size(), &v), PV_OK);
    std::memset(buf, 0xaa, sizeof(buf));
    int rc = pv_vault_record_load(v, "shares", buf, sizeof(buf), &len);
    CHECK(rc == PV_ERR_WRONG_VMK || rc == PV_ERR_AUTH_FAILED);
    CHECK(all_zero(buf, sizeof(buf)));
    pv_vault_close(v);

    // A damaged ciphertext byte fails authentication.
    CHECK_EQ(pv_vault_open(kVault.c_str(), ts::test_vmk(), PV_VMK_BYTES, &v), PV_OK);
    ts::Bytes damaged = ts::read_file(kRecord);
    damaged[damaged.size() - 1] ^= 0x01;
    ts::write_file(kRecord, damaged);
    CHECK_EQ(pv_vault_record_load(v, "shares", buf, sizeof(buf), &len), PV_ERR_AUTH_FAILED);
    CHECK(all_zero(buf, sizeof(buf)));
    pv_vault_close(v);

    // Erase removes every record and partial with the rest.
    ts::write_file(kRecord + ".partial", ts::Bytes(10, 0x11));
    ts::write_file(kVault + "/identity.pvo.partial", ts::Bytes(10, 0x11));
    CHECK_EQ(pv_vault_destroy_files(kVault.c_str()), PV_OK);
    CHECK(!ts::path_exists(kRecord));
    CHECK(!ts::path_exists(kVault + "/other_1.pvo"));
    CHECK(!ts::path_exists(kVault));
}

void names_and_arguments() {
    ts::remove_tree(kVault);
    CHECK_EQ(pv_vault_create(kVault.c_str()), PV_OK);
    pv_vault* v = nullptr;
    CHECK_EQ(pv_vault_open(kVault.c_str(), ts::test_vmk(), PV_VMK_BYTES, &v), PV_OK);
    uint8_t buf[16];
    size_t len = 0;
    uint8_t data[4] = {1, 2, 3, 4};
    const char* bad[] = {"", "Shares", "sha-res", "shares.pvo", "../x", "identity",
                         "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", " s", nullptr};
    for (const char* n : bad) {
        CHECK_EQ(pv_vault_record_store(v, n, data, sizeof(data)), PV_ERR_INVALID_ARGUMENT);
        CHECK_EQ(pv_vault_record_load(v, n, buf, sizeof(buf), &len), PV_ERR_INVALID_ARGUMENT);
        CHECK_EQ(pv_vault_record_remove(v, n), PV_ERR_INVALID_ARGUMENT);
    }
    // The longest allowed name.
    const char* longest = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    CHECK_EQ(pv_vault_record_store(v, longest, data, sizeof(data)), PV_OK);
    CHECK_EQ(pv_vault_record_remove(v, longest), PV_OK);
    CHECK_EQ(pv_vault_record_store(nullptr, "shares", data, sizeof(data)), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_vault_record_store(v, "shares", nullptr, 4), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_vault_record_store(v, "shares", data, PV_RECORD_MAX_BYTES + 1), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_vault_record_load(nullptr, "shares", buf, sizeof(buf), &len), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_vault_record_load(v, "shares", nullptr, 4, &len), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_vault_record_load(v, "shares", buf, sizeof(buf), nullptr), PV_ERR_INVALID_ARGUMENT);
    CHECK_EQ(pv_vault_record_remove(nullptr, "shares"), PV_ERR_INVALID_ARGUMENT);
    // The cap: a record of the largest size stores and loads.
    ts::Bytes big = ts::det_bytes(PV_RECORD_MAX_BYTES);
    CHECK_EQ(pv_vault_record_store(v, "big", big.data(), big.size()), PV_OK);
    ts::Bytes back(PV_RECORD_MAX_BYTES);
    CHECK_EQ(pv_vault_record_load(v, "big", back.data(), back.size(), &len), PV_OK);
    CHECK_EQ(len, big.size());
    CHECK(back == big);
    pv_vault_close(v);
    ts::remove_tree(kVault);
}

}  // namespace

int main() {
    CHECK_EQ(pv_init(), PV_OK);
    store_load_replace_remove();
    names_and_arguments();
    std::printf("record ok\n");
    return 0;
}
