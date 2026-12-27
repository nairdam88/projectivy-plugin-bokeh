# Bokeh

Animated wallpapers for [Projectivy Launcher](https://play.google.com/store/apps/details?id=com.spocky.projengmenu) on Android TV and Google TV.

Lava lamps, floating bubbles, or your own photo with a bit of life in it.

https://github.com/user-attachments/assets/dedf8761-a818-4f2a-acf0-6e56b76fcad6

56 seconds, with sound.

## Download and set up

You need **Projectivy Premium** and Android 8 or newer.

Open the **Downloader** app on your TV and enter code **`4621918`**, or [download the APK](../../releases/latest/download/bokeh-release.apk).

Once it's installed:

1. Open **Projectivy Settings → Appearance → Wallpaper → Launcher wallpaper**.
2. Choose **Bokeh**.

That's it, the wallpaper starts moving.

To change how it looks, open **Bokeh** from your apps. Everything you change is previewed live. When you like it, choose **Apply** and wait until it says **Done**, which takes a minute or two. Then go back to the home screen.

## Important: turn off Projectivy's shadow

Projectivy draws a dark shadow over your wallpaper. On soft backgrounds like these, it can show up as ugly rings or stripes that don't move.

To get rid of them, open **Projectivy Settings → Appearance → Wallpaper → Picture adjustment** and set **Shadow overlay opacity** to **0%**.

| Shadow on | Shadow at 0% |
|---|---|
| ![Bokeh wallpaper with stepped rings along the left and bottom](docs/shadow-on.jpg) | ![The same wallpaper without rings](docs/shadow-off.jpg) |

The rings are exaggerated here so you can see them in a small picture. On a TV they're fainter.

## What you can change

| | |
|---|---|
| **Motion** | Lava lamp, floating or colliding |
| **Shapes** | Circles, hexagons, rings or mixed |
| **Colors** | 10 palettes, or your own |
| **Bubbles** | Amount, size, speed, brightness and transparency |
| **Your photo** | 8 slow motions, plus speed and blur. The bubbles take their colors from the photo |

Don't like where the bubbles are? Press **Shuffle**.

## For OLED TVs

Pick the **OLED Amber** or **OLED Teal** palette. The background is pure black, so your TV can switch those pixels off, and only the bubbles glow. Any other look becomes pure black too if you set **Background color** to black.

Turn off Projectivy's shadow as described above, or the black turns dark grey.

![Amber bubbles on pure black](docs/oled.jpg)

## Screenshots

| Lava lamp | Colliding hexagons | Your own photo |
|---|---|---|
| ![Grey lava lamp](docs/lava.jpg) | ![Blue hexagons](docs/shapes.jpg) | ![Fern photo with green bubbles](docs/photo.jpg) |

| Photo settings | Bubble settings |
|---|---|
| ![Photo settings](docs/settings-photo.jpg) | ![Bubble settings](docs/settings-bubbles.jpg) |

## Good to know

- **Can't find your photos?** Copy them to the TV's own storage and allow Bokeh to see your photos when it asks.
- **Wallpaper didn't change?** Stay on the home screen for a minute.
- **Old or unusual TV?** If it can't make the wallpaper in 1080p, Bokeh makes it in 720p without the TV's video hardware. That takes longer.
- **Privacy:** no account, no ads, no internet access. Your photos stay on your TV.

Found a bug or have an idea? [Open an issue](../../issues).

## Build it yourself

You need JDK 21 and the Android SDK.

```
./gradlew assembleRelease
```

## License

[Apache 2.0](LICENSE). Bokeh is a hobby project and isn't affiliated with Projectivy.
