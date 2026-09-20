# RTLume IDE 產品定義（M7）

這個目錄放的是「把 RTLume 包成一個獨立品牌 IDE」所需的 IntelliJ Platform 建置設定
（`ProductProperties` 子類別、`ApplicationInfo.xml`、Bazel 建置入口），**不是** RTLume
外掛本身（外掛原始碼在 `../plugin/`）。

## 為什麼放在這裡，不 fork intellij-community（決策 D7）

見 `PLAN.md` 的 M7 小節，決策 D7：

- 產品原始碼放在 `RTLume/product/`，**不 fork** `intellij-community`。
- 建置時把這個目錄複製（或 symlink）進一份 `intellij-community` clone 裡的
  `rtlume-ide/` package，再用 Bazel 建置。
- 理由：
  - clone 保持可拋棄、可重抓——平台升版不必處理 rebase 衝突。
  - 產品設定（品牌、bundled plugin 清單等）跟著 RTLume 自己的 git 歷史走，
    不會混進 intellij-community 的提交歷史。
- symlink 是否被 Bazel 接受，要在 M7b 用真的建置驗證，不行就退回複製。**這件事
  目前還沒驗證過。**

## 怎麼建置（待 M7b 驗證後定稿）

目前的設想（**尚未跑過，指令可能會變**）：

```bash
# 1. 準備一份 intellij-community clone（M7a 已驗證過的那份）
# 2. 把這個目錄接進 clone
#    先刪掉舊的：cp -r 與 ln -s 在目的地已存在時都會改成「放進去」而不是「取代」，
#    第二次執行就會變成 rtlume-ide/product/，而程式碼裡的路徑是 rtlume-ide/，對不起來。
rm -rf ~/Developer/intellij-community/rtlume-ide
cp -r product ~/Developer/intellij-community/rtlume-ide
# 或用 symlink（M7b 待驗證 Bazel 接不接受）：
# ln -s "$(pwd)/product" ~/Developer/intellij-community/rtlume-ide

# 3. 在 clone 裡跑建置
cd ~/Developer/intellij-community
bazel run //rtlume-ide:i_build_target
```

`dev/build-ide.sh` 之後會把上面幾步包起來，目前還沒寫。

## clone 內部的規矩：改完要跑 jpsModelToBazel

`intellij-community` clone 的 `AGENTS.md` 要求：**改過 `*.iml`、`BUILD.bazel` 或
`.idea/` 檔案之後，要跑 `./build/jpsModelToBazel.cmd` 同步。**

`product/BUILD.bazel` 目前只有手寫的 `i_build_target` 這個 `java_binary` 區塊
（仿 `python/build/BUILD.bazel` 的形狀）。真正能建置所需的
`### auto-generated section`（`build` target 等）要在這個目錄接進 clone 之後、
跑過 `jpsModelToBazel.cmd`，才會被產生出來。這一步是 M7b 的後續工作，
還沒做。

## 目前還不存在的東西

- **品牌資產**（icns、ico、png、splash、DMG 背景圖、About 頁圖）—— M7e。
  `RTLumeApplicationInfo.xml` 與 `RTLumeProperties.kt` 裡已經先把檔名/路徑
  寫死，用 `TODO(M7e)` 註解標出來，實際檔案要等 M7e 才生出來。
- **RTLume 外掛整合**（把 `../plugin/` 裝進這個 IDE）—— M7c，spike 見決策 D8。
  `RTLumeProperties.kt` 裡目前**沒有**把 RTLume 外掛加進
  `bundledPluginModules`，只留了 TODO 說明兩條候選路線。
- **Linux / Windows 客製化**（file associations、安裝程式外觀等）—— M7g，
  `RTLumeProperties.kt` 裡的 `createWindowsCustomizer` / `createLinuxCustomizer`
  先留最小實作。
- **簽章與公證**——決策 D9：M7 只出未簽章的 `.dmg`，簽章另開議題。
- **`### auto-generated section`**（見上一節）——要接進 clone 之後才產生。

## 這些檔案現在編不動，是預期的

`product/src/*.kt` 依賴 `org.jetbrains.intellij.build.*` 這些 intellij-community
build-scripts 模組，只有把這個目錄接進一份 clone、在它的 JPS/Bazel 模組圖裡，
才編得動。這一輪（M7b 第一步）只是照 PyCharm Community 的骨架換成 RTLume 的值，
**不代表已經驗證過能建置**——建置驗證是 M7b 後續要做的事。
