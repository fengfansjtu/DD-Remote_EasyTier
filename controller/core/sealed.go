// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package core

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"errors"
)

const sealVersion = 1

// sealBox is AES-256-GCM with a fresh random 96-bit nonce per record, bound to a label as associated data so a
// record sealed for one purpose cannot be passed off as another. Layout: version byte, nonce, ciphertext and tag.
type sealBox struct {
	aead cipher.AEAD
	aad  []byte
}

func newSealBox(key []byte, label string) (*sealBox, error) {
	if len(key) != 32 {
		return nil, errors.New("the key must be 32 bytes")
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	return &sealBox{aead: aead, aad: []byte("ddremote/" + label + "/v1")}, nil
}

func (b *sealBox) seal(plain []byte) []byte {
	nonce := make([]byte, b.aead.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		panic(err)
	}
	out := append([]byte{sealVersion}, nonce...)
	return b.aead.Seal(out, nonce, plain, b.aad)
}

func (b *sealBox) open(sealed []byte) ([]byte, error) {
	n := b.aead.NonceSize()
	if len(sealed) < 1+n+b.aead.Overhead() || sealed[0] != sealVersion {
		return nil, errors.New("unknown record")
	}
	return b.aead.Open(nil, sealed[1:1+n], sealed[1+n:], b.aad)
}
