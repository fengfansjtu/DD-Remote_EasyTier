# Controllers

All controllers use the same Go core and web pages. The Android host serves the remote view
from `web/`; the shared core serves device selection, connection settings and updates from
`core/shell/`. Desktop windows start the core as a helper process. Android and iOS link it
through `core/mobile/`.

Platform windows pass system events into the shared pages and handle native capabilities
such as opening verified updates or requesting device-owner authentication. The native bridge
accepts messages from the shell's top frame. Session pages remain on separately authorized
loopback tunnel origins.

See the [build guide](../docs/en/build.md) for commands and prerequisites, and the
[remote-use guide](../docs/en/remote.md) for the trust and connection model.
