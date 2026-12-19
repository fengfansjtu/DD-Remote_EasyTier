# Brand

The two Ds represent a phone and its screen shown on another device. The host has a white
tile, the controllers have a sapphire tile, and the two roles remain distinct in monochrome.

Run `python3 scripts/update-brand-assets.py` on macOS to regenerate the SVG sources and native
app icons together. The website's tests check its copies against the generated artwork in
`design/`. The app builds copy the shared controller artwork and `ui.css` into the web assets.
