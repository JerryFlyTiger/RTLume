# RTLume IDE 產品定義（M7）

這個目錄放的是「把 RTLume 包成一個獨立品牌 IDE」所需的 IntelliJ Platform 建置設定
（`ProductProperties` 子類別、`ApplicationInfo.xml`、Bazel 建置入口），**不是** RTLume
外掛本身（外掛原始碼在 `../plugin/`）。

## 兩個模組，仿 PyCharm 的切法

跟 PyCharm Community 一樣拆成資源模組＋建置程式模組：

- `product/dev.rtlume.ide.iml`：模組 `dev.rtlume.ide`，有 `resources/`（`java-resource`）與 `src/`
  兩個 content root。`src/` 放 `RtlumeExternalProductResourceUrls`；相依與
  `idea/customization/base` 相同（kotlin-stdlib、`intellij.platform.ide.impl`、
  `intellij.platform.ide.util.io`）。這是 `RTLumeProperties.kt` 的 `applicationInfoModule`，也在
  `productImplementationModules` 裡。對應 PyCharm 的 `python/intellij.pycharm.community.iml`
  （PyCharm 的 `ide-common/src` 程式碼量遠大於我們）。
- `product/build/dev.rtlume.ide.build.iml`：模組 `dev.rtlume.ide.build`，`src/` 是原始碼根。
  對應 PyCharm 的 `python/build/intellij.pycharm.community.build.iml`，依賴清單是那份減掉
  Python 專屬與 TEST scope 的項目。

## 為什麼放在這裡，不 fork intellij-community（決策 D7）

見 `PLAN.md` 的 M7 小節，決策 D7：

- 產品原始碼放在 `RTLume/product/`，**不 fork** `intellij-community`。
- 建置時把這個目錄複製進一份 `intellij-community` clone 裡的 `rtlume-ide/` package，
  再用 Bazel 建置。
- 理由：
  - clone 保持可拋棄、可重抓——平台升版不必處理 rebase 衝突。
  - 產品設定（品牌、bundled plugin 清單等）跟著 RTLume 自己的 git 歷史走，
    不會混進 intellij-community 的提交歷史。
- `dev/build-ide.sh`（見下）目前用**複製**，不是 symlink：Bazel 接不接受 symlinked package
  這件事還沒有真的建置驗證過，複製是先求能動的保守選擇，不是 D7 的最終定案。

D7 定的是 flat 佈局：`product/` 整包複製成 `<clone>/rtlume-ide/`，`product/build/` 就落在
`<clone>/rtlume-ide/build/`。所以 Bazel target 是 `//rtlume-ide/build:i_build_target`，
`RTLumeProperties.kt` 裡 `communityHome.resolve("rtlume-ide/resources")`、
`communityHome.resolve("rtlume-ide/images")` 這兩個路徑才會對得起來。

## 怎麼建置

```bash
bash dev/build-ide.sh
```

這個腳本會做：

1. preflight（clone 存在、tag 對、`android/` 對、有 GNU timeout）。
2. `xmllint` 驗 `product/` 底下每個 `.iml`/`.xml`/`.svg` 的格式（SVG 也是 XML，同樣不能踩到
   `--` in-comment 的雷）。
3. `dev/preflight-product.sh`：20 條靜態檢查，把上游建置會驗的條件（appinfo 必填欄位、
   版本號對 clone 的 `build.txt`、產品 plugin descriptor、`.iml` 的 source root、
   四張品牌圖）在真建置前一次驗完。FAIL 就 abort（exit 9）。
4. `dev/stage-rtlume-bundle.sh`：跑 `./gradlew :plugin:buildPlugin` 建置 RTLume 外掛，
   抓 slang-server、verible-verilog-format、verible-verilog-lint 的 macos-arm64 與 linux-x64 執行檔，
   staging 到 `<clone>/out/rtlume-bundle/{plugin,bin-macos-arm64,bin-linux-x64}`（M7c、M7g）。
   兩個平台每次都一起產出。macos-arm64 的三個檔在本機跑 `--version` 驗證；
   linux-x64 的檔不能在 mac 執行，只用 `file` 驗是 ELF 64-bit x86-64 並檢查執行權限位。
5. `rm -rf <clone>/rtlume-ide && cp -R product <clone>/rtlume-ide`
   （先刪再複製，是冪等的；`cp -R` 在目的地已存在時會變成「放進去」而不是「取代」，
   第二次執行就會變成 `rtlume-ide/product/`，所以一定要先 `rm -rf`）。
6. 冪等地把兩個 `.iml` 註冊進 `<clone>/.idea/modules.xml`（已存在的條目不重複插入）。
7. 在 clone 裡跑 `./build/jpsModelToBazelCommunityOnly.cmd`，讓它讀 `modules.xml` 產生
   `rtlume-ide/BUILD.bazel`、`rtlume-ide/build/BUILD.bazel` 的 `### auto-generated section`。
8. 檢查上一步真的產生了 `name = "build"` 這個 target。
9. 把 M7a 驗證過的 `dev/m7a-validate-toolchain.sh` 指向 `//rtlume-ide/build:i_build_target`
   跑下去，出口要求 `.dmg` 存在（`M7A_REQUIRE_DMG=1`）。預設跳過 `search_index` 等 5 個
   建置步驟，用 `M7A_SKIP_STEPS` 覆寫（設成空字串就一個都不跳）。

### Linux 建置（M7g）

```bash
RTLUME_TARGET=linux bash dev/build-ide.sh   # 由使用者用 `!` 跑
```

- 前面的步驟相同，只是最後產出 linux-x64 的 tarball。log 在 `logs/m7b-linux/`。
- 產物是 `out/rtlume/artifacts/rtlume-<build>.tar.gz`。
- 建置後自動跑 `dev/check-linux-tarball.sh`，檢查 tarball 的內容（外掛、`bin-linux-x64`
  三個執行檔、授權檔、One Dark Theme 等）。
- Linux 冒煙測試在 CI：`.github/workflows/smoke-linux.yml`（`workflow_dispatch`）。
  要先把 tar.gz 傳成 GitHub release 的 prerelease（不可以是 draft），再手動觸發 workflow。
  注意：repo 公開後，上傳 prerelease 就等於公開散布未簽章的 IDE tarball。跑完要立刻刪掉 release 與 tag。
- 上游每次建置都會清空 `out/rtlume/`（`cleanOutDir` 預設 true），所以 linux 建置會刪掉
  上一次的 `.dmg`，mac 建置會刪掉 tar.gz。`dev/build-ide.sh` 的真建置在交給上游之前，
  會把 `<clone>/out/rtlume/artifacts/` 裡的 `.dmg` / `.tar.gz`，連同同 basename 的旁檔
  （`.sit`、`.sha256` 等）搬到 `<clone>/out/rtlume-kept/`，要找舊產物去那裡。
  - `out/rtlume-kept/` 已有同名檔時，舊的改名成 `.prev`，只保留一代。
  - 乾跑（`BUILD_IDE_DRY_RUN=1`）不搬。xmllint／preflight／stage 失敗等早期 abort 也不會搬。
  - 其他報告檔（`content-report.zip` 等）會被上游清空，不保留。
  - 跑過 build-ide 之後 `.dmg` 可能已經在 `out/rtlume-kept/`，這時
    `dev/smoke-ide.sh` 要把路徑當參數傳入。

`BUILD_IDE_DRY_RUN=1` 可以在不碰真 clone、不跑 jps/bazel 的情況下把前面幾步跑一遍，
用來驗證腳本本身的邏輯（見腳本內註解）。
注意：`M7A_*` 參數驗證在乾跑出口之前，所以乾跑時壞的 `M7A_*` 值也會 rc 9，
而且乾跑同樣需要 `dev/m7a-validate-toolchain.sh` 存在。

## clone 內部的規矩：改完要跑 jpsModelToBazelCommunityOnly.cmd

`intellij-community` clone 的 `AGENTS.md:44` 要求：**改過 `*.iml`、`BUILD.bazel` 或
`.idea/` 檔案之後，要跑同步腳本。** 但 `AGENTS.md:46` 寫的 `./build/jpsModelToBazel.cmd`
**在這份 community-only clone 裡不存在**；實際存在、而且會讀 `.idea/modules.xml`
載入整個 JPS 專案模型的是 `./build/jpsModelToBazelCommunityOnly.cmd`
（`JpsModuleToBazel.kt:87-92`）。`dev/build-ide.sh` 跑的是後者。

`product/build/BUILD.bazel` 目前只有手寫的 `i_build_target` 這個 `java_binary` 區塊
（仿 `python/build/BUILD.bazel` 的形狀）。真正能建置所需的
`### auto-generated section`（`build` target 等）要在這個目錄接進 clone、兩個模組都
註冊進 `modules.xml` 之後，跑過同步腳本，才會被產生出來——`dev/build-ide.sh` 的第 7、8 步
就是在做這件事（步驟編號已對齊腳本的 1-9），還沒有真的跑過（要等 M7b 之後的真建置驗證）。

## 目前還不存在的東西

- **品牌資產**（splash、About 頁圖等）—— M7e 已完成。`ProductImageFiles.kt` 要求的四個檔案
  （`images/{win/product.ico,mac/product.icns,mac/dmg_background.tiff,linux/product_128.png}`）
  與 `RTLumeApplicationInfo.xml` 參照的 `resources/{rtlume_logo.png,rtlume.svg,rtlume_16.svg}`
  由 `dev/make-brand-images.py` 從 `branding/` 下的 SVG 原稿光柵化產生，圖形內容以
  `branding/*.svg` 為準，改動請先改 SVG 再重跑腳本。
- **RTLume 外掛整合**（把 `../plugin/` 裝進這個 IDE）—— M7c 已完成，走的不是
  `bundledPluginModules` / `PluginLayout` 路線（D8 的 `withCustomAsset` 逃生口最終沒有用上），
  而是平台的 `third-party-plugins/` 目錄掃描（clone 的
  `PluginDescriptorLoader.kt:432-449`）。`RTLumeProperties.kt` 的
  `createMacCustomizer().copyAdditionalFiles` 會把 `dev/stage-rtlume-bundle.sh` 產出的
  `<clone>/out/rtlume-bundle/plugin/` 整棵複製到 `RTLume.app/Contents/third-party-plugins/rtlume/`，
  arm64 build 另外把 `bin-macos-arm64/`（slang-server、verible-verilog-format、
  verible-verilog-lint）複製到 `.../rtlume/bin/` 並加上 `extraExecutables` 讓它們保有執行權限。
  `dev/preflight-product.sh` 的 check 13 確保 `out/rtlume-bundle` 這個路徑字面值在
  `RTLumeProperties.kt` 與 `dev/build-ide.sh` 兩邊一致。
- **ExternalProductResourceUrls 覆寫**—— M7f-3 起放在產品模組，不在外掛裡：
  類別是 `product/src/dev/rtlume/ide/RtlumeExternalProductResourceUrls`，註冊檔是
  `product/resources/META-INF/rtlume-customization.xml`，由 `RTLumeProperties.kt` 的
  `deprecatedInclude("dev.rtlume.ide", "META-INF/rtlume-customization.xml")` 帶進產品 descriptor
  （`RTLumePlugin.xml` 有鏡像 xi:include）。外掛不再 optional depends
  `com.intellij.modules.rtlume`，`rtlume-product.xml` 已刪除；alias 保留給未來外掛用。
- **Linux 客製化**—— M7g 已完成。`createLinuxCustomizer` 用和 Mac 共用的
  `copyRtlumeFiles` 複製外掛整棵、`bin-linux-x64/`、授權檔與 One Dark Theme，
  並加 `extraExecutables`（`third-party-plugins/rtlume/bin/*`）保留執行權限。
  `dev/preflight-product.sh` 的 check 20 檢查兩個 customizer 的呼叫與
  `dev/stage-rtlume-bundle.sh` 的 `bin-*` 目錄對得上。
- **Windows 客製化**（file associations、安裝程式外觀等）—— 還沒做，
  `createWindowsCustomizer` 仍是最小實作。
- **簽章與公證**——決策 D9：M7 只出未簽章的 `.dmg`，簽章另開議題。
- **`### auto-generated section`**（見上一節）——要接進 clone 並跑過同步腳本之後才產生。

## 這些檔案現在編不動，是預期的

`product/build/src/*.kt` 依賴 `org.jetbrains.intellij.build.*` 這些 intellij-community
build-scripts 模組，只有把這個目錄接進一份 clone、在它的 JPS/Bazel 模組圖裡，
才編得動。這一輪（M7b）只是照 PyCharm Community 的骨架換成 RTLume 的值，並補齊
`dev/build-ide.sh` 需要的兩個 `.iml`，**不代表已經驗證過能建置**——建置驗證是
`dev/build-ide.sh` 真跑一次才知道的事。
