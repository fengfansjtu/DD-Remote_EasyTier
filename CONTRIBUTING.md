<!-- SPDX-FileCopyrightText: 2026 ybblab -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Contributing to DD-Remote

Issues and pull requests are welcome in English or Chinese. For larger changes, open an issue
first so we can agree on the approach. Report security problems privately via [SECURITY.md](SECURITY.md).

For a bug, include the phone model and Android version, engine start method, controller platform,
and network path. Leave out screenshots of personal content, pairing codes, tokens and device serials.

Use the [build guide](docs/en/build.md) for prerequisites and commands. Describe the checks you ran
and any behavior you observed on a device or simulator.

For a release, write equivalent entries in the [English](docs/en/CHANGELOG.md) and
[Simplified Chinese](docs/zh-CN/CHANGELOG.md) changelogs. Keep the published notes accurate for
each package, especially when signing or platform support changes.

New dependencies need a reason, a compatible licence and attribution in [NOTICE](NOTICE).
The Go licence inventory is maintained by `scripts/go-licenses.py`.

By contributing you agree that your contribution is licensed under the Apache License 2.0.
