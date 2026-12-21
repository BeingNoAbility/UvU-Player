package security

import (
	"fmt"
	"strings"
)

const (
	obfuscatedGatewayAPIKeyHex      = "455359564d405400420f01547550706f744343706604567b720462070755766f7a5973040558070e75726204727e7b59"
	obfuscatedDandanProxyURLHex     = "5f434347440d18184259425056435240564e1907000506070705194f4e4d18535659535659"
	obfuscatedBangumiAPIBaseURLHex  = "5f434347440d18184259425056435240564e1907000506070705194f4e4d1855505a"
	obfuscatedBangumiImageBaseHex   = "5f434347440d18184259425056435240564e1907000506070705194f4e4d1855505a185e"
	obfuscatedGatewayUserAgentHex   = "6259621a675b564e5245180719051904171f505e435f42551954585a1840525e4e5859504d5259465e186259621a675b564e52451e"
)

func gatewayMask() byte {
	return (0x3 << 4) | 0x7
}

func DecodeObfuscated(hexStr string, mask byte) (string, error) {
	if len(hexStr)%2 != 0 {
		return "", fmt.Errorf("invalid obfuscated hex length")
	}
	out := make([]byte, len(hexStr)/2)
	for i := 0; i < len(hexStr); i += 2 {
		hi, ok1 := hexNibble(hexStr[i])
		lo, ok2 := hexNibble(hexStr[i+1])
		if !ok1 || !ok2 {
			return "", fmt.Errorf("invalid obfuscated hex char")
		}
		out[i/2] = ((hi << 4) | lo) ^ mask
	}
	return string(out), nil
}

func hexNibble(b byte) (byte, bool) {
	switch {
	case b >= '0' && b <= '9':
		return b - '0', true
	case b >= 'a' && b <= 'f':
		return b - 'a' + 10, true
	case b >= 'A' && b <= 'F':
		return b - 'A' + 10, true
	default:
		return 0, false
	}
}

func mustDecode(hexStr string) string {
	s, err := DecodeObfuscated(hexStr, gatewayMask())
	if err != nil {
		panic(err)
	}
	return strings.TrimRight(s, "/")
}

func DandanplayProxyURL() string      { return mustDecode(obfuscatedDandanProxyURLHex) }
func BangumiGatewayAPIBaseURL() string { return mustDecode(obfuscatedBangumiAPIBaseURLHex) }
func BangumiGatewayImageBaseURL() string { return mustDecode(obfuscatedBangumiImageBaseHex) }
func GatewayAPIKey() string           { return mustDecode(obfuscatedGatewayAPIKeyHex) }
func GatewayUserAgent() string        { return mustDecode(obfuscatedGatewayUserAgentHex) }
