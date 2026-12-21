package dandan

import (
	"crypto/md5"
	"encoding/hex"
	"io"
	"os"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
)

// PrefixMD5MaxBytes matches spec/fixtures/dandanplay_signature.json (16 MiB).
const PrefixMD5MaxBytes = config.DefaultPrefixHashMaxBytes

// HashFilePrefixMD5 streams up to 16 MiB of a local file without loading large buffers in RAM
// and returns (totalFileSizeBytes, lowercaseHexMD5).
func HashFilePrefixMD5(filePath string) (int64, string, error) {
	f, err := os.Open(filePath)
	if err != nil {
		return 0, "", err
	}
	defer f.Close()

	st, err := f.Stat()
	if err != nil {
		return 0, "", err
	}

	h := md5.New()
	if _, err := io.CopyN(h, f, PrefixMD5MaxBytes); err != nil && err != io.EOF {
		return 0, "", err
	}
	return st.Size(), hex.EncodeToString(h.Sum(nil)), nil
}

// HashReaderPrefixMD5 hashes up to maxBytes from r.
func HashReaderPrefixMD5(r io.Reader, maxBytes int64) (string, error) {
	if maxBytes <= 0 {
		maxBytes = PrefixMD5MaxBytes
	}
	h := md5.New()
	if _, err := io.CopyN(h, r, maxBytes); err != nil && err != io.EOF {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}
