# libimagegen.so (3.7.110 img2img 包装层补丁源)

上游：MobiInfer-Android `tools/imagegen/{imagegen.h,imagegen.cpp}` 与
`Android-App/MobiInfer-Android/app/src/main/cpp/{image_jni.cpp,android_env_guard.h}`。
仓库里实际加载的是 `app/src/main/jniLibs/arm64-v8a/libimagegen.so`（不参与 Gradle CMake 构建）。

3.7.110 修改点：
- `imagegen.h`：`imagegen_gen_params` 末尾追加 `init_image_rgb / init_image_width / init_image_height / strength`。
- `imagegen.cpp`：`imagegen_generate()` 把参考图填进 `sd_img_gen_params_t::init_image` 与 `::strength`，复用 sdcpp 已有的 img2img 管线（`encode_first_stage`）。
- `image_jni.cpp`：抽出 `run_generate(...)`，新增 `Java_com_mobiinfer_demo_ImageEngine_nativeGenerateImg2Img`（RGB 字节数组 + 原图尺寸 + strength），旧 `nativeGenerate` 保留。

编译方式（NDK r30，aarch64-linux-android29-clang++，`-Os -static-libstdc++`）：
需要 sdcpp-hexagon 头文件（`stable-diffusion.h`、`core/util.h`、`stb_image_write.h` 等）以及官方 `libstable-diffusion.so` 作为链接输入：
`-shared -Wl,-soname,libimagegen.so -Wl,-z,max-page-size=16384 -L<jniLibs/arm64-v8a> -lstable-diffusion -llog -lomp -lm -ldl`，产物 strip 后约 79KB，替换 `jniLibs/arm64-v8a/libimagegen.so`。
