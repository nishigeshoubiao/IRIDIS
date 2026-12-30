# libimagegen.so (v0.5.14 + IRIDIS img2img 包装层补丁源)

上游：MobiInfer-Android `v0.5.14` 的
`tools/imagegen/{imagegen.h,imagegen.cpp,c_abi_guard.h,image_policy.h}` 与
`Android-App/MobiInfer-Android/app/src/main/cpp/{image_jni.cpp,android_env_guard.h,android_prop_registry.h,jni_guard.h,jni_utf8.h}`，
以及 `patches/sdcpp/60-sd-moe-context.patch` 提供的 `sd_moe_provider.h`。

仓库里实际加载的是 `app/src/main/jniLibs/arm64-v8a/libimagegen.so`（不参与 Gradle CMake 构建），
与官方 v0.5.14 的 `libstable-diffusion.so`、`libggml-htp-img-v73/75/79/81/85.so` 配套使用（3.7.187 已按 v0.5.14 全部 20 个 sdcpp 补丁重新编译，`image_policy.h` 同步 v0.5.14 并附带 `ram_tier.h`）。

IRIDIS 保留的定制补丁（3.7.110，3.7.172 迁移到 v0.5.13 底稿）：
- `imagegen.h`：`imagegen_gen_params` 末尾追加 `init_image_rgb / init_image_width / init_image_height / strength`。
- `imagegen.cpp`：`imagegen_generate()` 把参考图填进 `sd_img_gen_params_t::init_image` 与 `::strength`，复用 sdcpp 的 img2img 管线。
- `image_jni.cpp`：新增 `nativeSetenv` 兼容入口；抽出 `run_generate(...)`，新增 `Java_com_mobiinfer_demo_ImageEngine_nativeGenerateImg2Img`，旧 `nativeGenerate` 保留；同时保留 v0.5.13 新增的 `nativeCheckCpuSupport / nativeConfigureRuntime / nativeInitEx / nativeMoeReportedBytes`。

编译方式（NDK r30，aarch64-linux-android31-clang++，`-O2 -static-libstdc++`）：
需要按顺序打完全部 `patches/sdcpp/series` 补丁的 v0.5.14 stable-diffusion.cpp 源码（commit
`be486498eadc29dc3cd234d944c2180ed42b1415`，ggml `a5915eb0e47adef21c3f25b889a008925ea838c2`）作为头文件来源，
以及官方 v0.5.14 的 `libstable-diffusion.so` 作为链接输入：

```
$CXX -shared -fPIC -O2 -std=c++17 -static-libstdc++ -Wl,--gc-sections \
  -Wl,-soname,libimagegen.so -Wl,-z,max-page-size=16384 \
  -DIMAGEGEN_CPU_ARM_ARCH='"armv8.2-a+dotprod+fp16"' \
  -I<patched-sdcpp>/include -I<patched-sdcpp>/src -I<patched-sdcpp>/thirdparty -I<patched-sdcpp>/ggml/include \
  imagegen.cpp image_jni.cpp \
  -L<dir-with-libstable-diffusion.so> -lstable-diffusion -llog -lomp -lm -ldl \
  -o libimagegen.so
```

`libstable-diffusion.so`、图片 HTP skels 直接取自官方 v0.5.14 APK；`MossNpu.kt` 在加载后调用
`nativeConfigureRuntime(filesDir, nativeLibraryDir)` 与 `nativeCheckCpuSupport()`，初始化路径对齐官方。
