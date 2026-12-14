// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

//go:build !android && !darwin

package ddcore

// Desktop systems detect local interfaces directly via Go stdlib net.Interfaces.
func setNetwork(string, string) bool { return false }

func prepare(string) {}
