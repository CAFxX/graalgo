// Regression test for bug-107 (P0): crypto/des Encrypt was key-independent
// and wrong — every key, DES and 3DES alike, encrypted "hello123" to
// 949a9c9c9f323133, and Decrypt of gc's ciphertext yielded garbage.
// Root cause: importSyntheticPackage silently dropped blank-var
// initializers, so crypto/des's `var _ = initFeistelBox()` never ran and
// the feistelBox S-box table stayed all zeros. The fix emits blank
// initializers as side-effect-only (Obj == -1) globals.
// Known answers verified under gc: DES key 12345678 -> c743cb7f7834ec59,
// DES key 87654321 -> adbdaf186f1071eb, 3DES keys 123456789012345678901234
// -> 27f1fe4e6fe356f0 and ABCDEFGHIJKLMNOPQRSTUVWX -> 95e7df18819668b5;
// decrypting gc's DES ciphertext recovers "hello123". Pre-fix every test
// below fails under graalgo (all encryptions return 949a9c9c9f323133).
package bug107des

import (
	"crypto/des"
	"encoding/hex"
	"testing"
)

func TestDESEncryptKnownAnswerK1(t *testing.T) {
	c, err := des.NewCipher([]byte("12345678"))
	if err != nil {
		t.Fatalf("des.NewCipher(k1): %v", err)
	}
	dst := make([]byte, 8)
	c.Encrypt(dst, []byte("hello123"))
	if got := hex.EncodeToString(dst); got != "c743cb7f7834ec59" {
		t.Fatalf("DES k1 encrypt = %s, want c743cb7f7834ec59", got)
	}
}

func TestDESEncryptKnownAnswerK2(t *testing.T) {
	c, err := des.NewCipher([]byte("87654321"))
	if err != nil {
		t.Fatalf("des.NewCipher(k2): %v", err)
	}
	dst := make([]byte, 8)
	c.Encrypt(dst, []byte("hello123"))
	if got := hex.EncodeToString(dst); got != "adbdaf186f1071eb" {
		t.Fatalf("DES k2 encrypt = %s, want adbdaf186f1071eb", got)
	}
}

func TestDESEncryptIsKeyDependent(t *testing.T) {
	src := []byte("hello123")
	c1, _ := des.NewCipher([]byte("12345678"))
	d1 := make([]byte, 8)
	c1.Encrypt(d1, src)
	c2, _ := des.NewCipher([]byte("87654321"))
	d2 := make([]byte, 8)
	c2.Encrypt(d2, src)
	if hex.EncodeToString(d1) == hex.EncodeToString(d2) {
		t.Fatalf("DES encrypt is key-independent: k1 and k2 both give %s", hex.EncodeToString(d1))
	}
}

func TestDESDecryptGCCiphertext(t *testing.T) {
	c, err := des.NewCipher([]byte("12345678"))
	if err != nil {
		t.Fatalf("des.NewCipher: %v", err)
	}
	ct, err := hex.DecodeString("c743cb7f7834ec59")
	if err != nil {
		t.Fatalf("hex.DecodeString: %v", err)
	}
	back := make([]byte, 8)
	c.Decrypt(back, ct)
	if string(back) != "hello123" {
		t.Fatalf("DES decrypt(gc ct) = %q, want hello123", string(back))
	}
}

func TestTripleDESEncryptKnownAnswers(t *testing.T) {
	src := []byte("hello123")
	cA, err := des.NewTripleDESCipher([]byte("123456789012345678901234"))
	if err != nil {
		t.Fatalf("des.NewTripleDESCipher(kA): %v", err)
	}
	dA := make([]byte, 8)
	cA.Encrypt(dA, src)
	if got := hex.EncodeToString(dA); got != "27f1fe4e6fe356f0" {
		t.Fatalf("3DES kA encrypt = %s, want 27f1fe4e6fe356f0", got)
	}
	cB, err := des.NewTripleDESCipher([]byte("ABCDEFGHIJKLMNOPQRSTUVWX"))
	if err != nil {
		t.Fatalf("des.NewTripleDESCipher(kB): %v", err)
	}
	dB := make([]byte, 8)
	cB.Encrypt(dB, src)
	if got := hex.EncodeToString(dB); got != "95e7df18819668b5" {
		t.Fatalf("3DES kB encrypt = %s, want 95e7df18819668b5", got)
	}
}
