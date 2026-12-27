# MobileSfM

Build: open this folder in Android Studio (JDK 17, NDK + CMake installed), let it sync, run on a real phone.

Scan: press Scan scene, move **sideways** around a textured, still object (turning in place will not work), then Stop + Save.

Get the files:

    adb pull /sdcard/Android/data/com.example.sfm/files/scan

Higher quality (dense) model on a PC with COLMAP (dense step needs an NVIDIA GPU):

    colmap automatic_reconstructor --workspace_path scan --image_path scan/images

Not included: bundle adjustment, loop closure, relocalisation, dense mesh on phone, GPU/NPU acceleration, IMU fusion.

Moving object: press Scan moving object, keep a rigid, textured object inside the box against a plain background, and turn it slowly. Bending or deforming things will not work.

## Shape2Mesh AI
Start the backend on a PC: `sh backend/setup.sh` (first run downloads the models). Put `http://PC-IP:8000` in the app; phone and PC on the same Wi-Fi.
The server has no login: use it only on a trusted network. Editor needs internet (Three.js CDN). Live video runs object detection only.
