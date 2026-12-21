package ptls

import (
	"crypto/md5"
	"encoding/hex"
	"errors"
	"regexp"
	"strconv"
	"strings"
	"sync/atomic"
)

const Protocol = "ptls"
const PoolProtocol = "ptls-pool"

func IsProtocol(name string) bool {
	return name == Protocol || name == PoolProtocol
}

type segment struct{ low, high int }

type Scheme struct {
	Text   string
	Digest string
	Warn   bool
	rules  [32][]segment
	stop   int
}

type Store = atomic.Pointer[Scheme]

var invalid = errors.New("invalid ptls scheme")
var keyPattern = regexp.MustCompile(`^(0|[1-9][0-9]?)$`)
var lengthPattern = regexp.MustCompile(`^[1-9][0-9]{0,4}$`)

func Parse(text string) (*Scheme, error) {
	if len(text) == 0 || len(text) > 65535 || strings.Contains(text, "\r") {
		return nil, invalid
	}
	s := &Scheme{Text: text}
	for _, line := range strings.Split(strings.TrimSuffix(text, "\n"), "\n") {
		key, rule, ok := strings.Cut(line, "=")
		if !ok {
			return nil, invalid
		}
		if key == "stop" {
			if s.stop != 0 || !keyPattern.MatchString(rule) {
				return nil, invalid
			}
			s.stop, _ = strconv.Atoi(rule)
			if s.stop < 1 || s.stop > 32 {
				return nil, invalid
			}
			continue
		}
		if !keyPattern.MatchString(key) {
			return nil, invalid
		}
		index, _ := strconv.Atoi(key)
		if index >= 32 || s.rules[index] != nil {
			return nil, invalid
		}
		parts := strings.Split(rule, ",")
		if len(parts) > 128 || (index == 0 && len(parts) != 1) {
			return nil, invalid
		}
		total := 0
		for i, p := range parts {
			if p == "c" && i > 0 && i < len(parts)-1 && parts[i-1] != "c" {
				s.rules[index] = append(s.rules[index], segment{})
				continue
			}
			a, b, ok := strings.Cut(p, "-")
			if !ok || !lengthPattern.MatchString(a) || !lengthPattern.MatchString(b) {
				return nil, invalid
			}
			lo, _ := strconv.Atoi(a)
			hi, _ := strconv.Atoi(b)
			total += hi
			if hi > 16384 || hi < lo || total > 65535 {
				return nil, invalid
			}
			s.Warn = s.Warn || hi > 1400 || lo == hi
			s.rules[index] = append(s.rules[index], segment{lo, hi})
		}
	}
	if s.stop == 0 || s.rules[0] == nil {
		return nil, invalid
	}
	for _, r := range s.rules[s.stop:] {
		if r != nil {
			return nil, invalid
		}
	}
	sum := md5.Sum([]byte(text))
	s.Digest = hex.EncodeToString(sum[:])
	return s, nil
}
