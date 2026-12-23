# Device test checklists

Two branches changed native camera behaviour and could only be verified on a real Android phone.
Both passed on a real device and are merged to `main`. Keep these lists for re-testing after
future Capacitor or camera changes.

## M1: Capacitor 8 → 9 (`lane/mobile/M1`)

**Before testing:** Capacitor CLI 9 needs **Node 24 or later**. When merging M1, also:
- change `node-version` in `.github/workflows/ci.yml` and `release.yml` from 22 to 24;
- change `engines.node` in `frontend/package.json` to `>=24`.

**Build changes to know about:**
- minSdk goes from 24 to 26, so Android 7.x can no longer install the app.
- targetSdk stays at 36 on purpose. Targeting 37 would require the new `ACCESS_LOCAL_NETWORK`
  permission to reach a server on your LAN.
- The app now draws edge-to-edge.

**Checklist:**
1. **Bulk scan with ML Kit:**
   - The camera shows through the WebView.
   - Barcodes are detected.
   - On first use, the Google scanner module installs.
2. **Thrift held-item mode:**
   - Confirm a barcode, then trigger the AI capture (pause → capture → resume).
   - There is no black screen, and the scanner comes back afterwards.
   - The fallback to the system camera still works.
3. **Shelf photo:** capture works both with the live preview and with the system camera
   fallback.
4. **Background and resume:**
   - Leave the app mid-scan and return; the scanner recovers.
   - The hardware back button works on the scan capture page.
5. **Edge-to-edge**, ideally on Android 14 or older:
   - The header and bottom tab bar don't sit under the system bars.
   - The camera, crop and lightbox screens are padded correctly.
6. **Server connection:**
   - Connect to the LAN server by IP or `.local` name, and to an HTTPS server that uses a
     user-installed certificate.
   - Log in.
7. **Upgrade install:** install over the existing debug build without uninstalling first.
8. **Dark mode:** it still follows the OS setting.

## F5: `usePhotoBurst` extraction (`lane/mobile/F5`)

This only moves camera code. The pause → 400 ms → capture → stop → resume sequence should
behave exactly as before.

1. Bulk scan: the ML Kit scanner starts and detects a barcode.
2. Tap Capture: a live preview opens with no black screen.
3. Take 3 or more photos in a burst:
   - The shutter stays enabled throughout.
   - The photos get the FRONT, BACK and SPINE angles.
4. Leave mid-burst with Next, "Done scanning", X or the hardware back button:
   - The scanner resumes with no black screen.
   - Re-entering the screen works.
5. Background the app and return, outside a burst: the scanner restarts with a live camera.
6. Background the app during a burst: no scanner restart fights the burst.
7. If the live preview fails, the OS camera opens for one photo and the scanner resumes
   afterwards.
8. Web: the camera starts on mount, photo capture works, and rotation works.
