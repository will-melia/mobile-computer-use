# Using it from Meta's Muse app

[← Back to the README](../README.md)

**No model of its own:** Muse does all the thinking, and this app only reads the screen and taps. The same goes for Claude Code.

For the Muse app on the Mac. Do steps 1 to 3 of the [quick start](../README.md#quick-start), then run `./scripts/muse.sh setup` and paste what it prints into Muse.
Muse asks to turn on Filesystem and to run the program; macOS may ask to let Muse use the local network.

- **Why a command, not a connector:** Muse calls custom connectors from Meta's cloud, so the phone would have to be reachable
  from the internet. Muse can run programs on the Mac, so `muse.sh` does one thing on the phone, prints the new screen and stops.
- **Approval:** `tap_sensitive` opens a window on the Mac each time, even if Muse may always run the program. No answer in 60 s
  means no. So sending or paying needs you at the Mac.
- **Not a wall:** a program Muse runs can do what you can, such as read the access token. Turning on Filesystem is what allows
  that. Do not let Muse always run anything, only `muse.sh`, and do not give it computer control while it uses the phone:
  it could press Allow itself.
- **Screenshots** go to `~/Muse/phone/screen.jpg`, replaced each time and deleted on `release`.
- Between two steps another agent can take the phone. Muse then gets a "not on the screen" error, not a wrong tap.
