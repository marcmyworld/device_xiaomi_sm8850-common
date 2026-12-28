# Common device tree for Xiaomi SM8850

Common device tree for **Xiaomi SM8850-AC (Snapdragon 8 Elite Gen 5)** devices, platform `canoe`.

## Generating the vendor tree

1. **Extract Blobs:** Run the extract script pointing to the unpacked stock dump:
   ```bash
   ./extract-files.py <path-to-unpacked-firmware>
   ```

2. Your extracted blobs are saved within a vendor tree located at `vendor/xiaomi/sm8850-common`.

## Credits
Structure follows the LineageOS Xiaomi SM8550 trees
([android_device_xiaomi_sm8550-common](https://github.com/LineageOS/android_device_xiaomi_sm8550-common)).
Initially generated with [aospdtgen](https://github.com/SebaUbuntu/aospdtgen).

## License
Apache-2.0. Proprietary files are redistributed as shipped in the stock firmware.
