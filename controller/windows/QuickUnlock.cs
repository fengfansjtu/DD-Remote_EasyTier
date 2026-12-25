// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

using System;
using System.Security.Cryptography;
using System.Security.Principal;
using System.Text;
using System.Text.RegularExpressions;

namespace DDRemote;

// Use the Windows Hello provider directly so unpackaged desktop installations can use it.
static class QuickUnlock
{
    static readonly CngProvider Passport = new("Microsoft Passport Key Storage Provider");
    const string CachePolicy = "NgcCacheType";
    const int AuthenticationMandatory = 1;

    static CngKey? Open(string name)
    {
        // Passport can report NTE_NO_KEY. CngKey.Exists only handles NTE_BAD_KEYSET.
        try { return CngKey.Open(name, Passport); }
        catch (CryptographicException ex) when ((uint)ex.HResult is 0x8009000D or 0x80090016) { return null; }
    }

    public static object Run(string id, string op, string scope, string challenge, IntPtr window, string reason)
    {
        if (!Regex.IsMatch(scope, @"\A[0-9a-f]{64}\z")) return new { id, ok = false };
        using var identity = WindowsIdentity.GetCurrent();
        var name = identity.User!.Value + "//DD-Remote/QuickUnlock/" + scope;
        if (op == "delete")
        {
            using var oldKey = Open(name);
            oldKey?.Delete();
            return new { id, ok = true };
        }
        if (op is not ("enable" or "sign")) return new { id, ok = false };
        if (op == "sign" && (challenge.Length != 44 || Convert.FromBase64String(challenge) is not { Length: 32 } nonce ||
                             Convert.ToBase64String(nonce) != challenge)) return new { id, ok = false };

        // Re-enrolment also requires a fresh Hello signature, without replacing a working key on cancel.
        using var key = Open(name) ?? (op == "enable"
            ? CngKey.Create(CngAlgorithm.Rsa, name, new CngKeyCreationParameters
            {
                Provider = Passport,
                ParentWindowHandle = window,
                Parameters =
                {
                    new CngProperty("Length", BitConverter.GetBytes(2048), CngPropertyOptions.None),
                    new CngProperty("Key Usage", BitConverter.GetBytes((int)CngKeyUsages.Signing), CngPropertyOptions.None),
                    new CngProperty(CachePolicy, BitConverter.GetBytes(AuthenticationMandatory), CngPropertyOptions.None)
                }
            })
            : null);
        if (key == null || key.KeyUsage != CngKeyUsages.Signing) return new { id, ok = false };
        // Fail closed if this provider cannot guarantee a gesture on every use.
        var policy = key.GetProperty(CachePolicy, CngPropertyOptions.None).GetValue();
        if (policy is not { Length: 4 } || BitConverter.ToInt32(policy) != AuthenticationMandatory)
            return new { id, ok = false };
        key.ParentWindowHandle = window;
        key.SetProperty(new CngProperty("Use Context", Encoding.Unicode.GetBytes(reason + "\0"), CngPropertyOptions.None));
        using var rsa = new RSACng(key);
        var data = op == "enable" ? RandomNumberGenerator.GetBytes(32)
            : Encoding.UTF8.GetBytes("DD-Remote quick unlock v1:" + challenge);
        var signed = rsa.SignData(data, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        if (op == "enable")
            return new { id, ok = true, algorithm = "RS256", publicKey = Convert.ToBase64String(rsa.ExportSubjectPublicKeyInfo()) };
        return new { id, ok = true, signature = Convert.ToBase64String(signed) };
    }
}
