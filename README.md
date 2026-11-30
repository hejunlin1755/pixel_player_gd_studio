# PixelPlayer

基于 [PixelPlayer](https://github.com/theovilardo/PixelPlayer) 的本地播放器，接上 [GD音乐台](https://music.gdstudio.xyz)。播放器原有的曲库、播放、歌词和设置都还在。

当前安装包：[v0.7.5-beta](https://github.com/hejunlin1755/pixel_player_gd_studio/releases/tag/v0.7.5-beta)

手机用 `arm64-v8a` 那一个。32 位设备用 `armeabi-v7a`。

## 现在怎么用

- 主搜索框同时查本机和 GD。打字不会上网，点键盘搜索或右边的搜索图标才会查在线。
- 点在线歌曲会先缓存再播放。长按或下载图标可以选择音质，把音频、歌词、封面存进 `Music/GD音乐台`。
- 重装之后，这个目录里已经下载的歌会重新扫进曲库。
- 听歌识曲可以用麦克风，也可以识别正在播放的声音。识别时会留一条前台通知。
- 设置 → 播放 → GD音乐台 → 获取方式：自动、仅 API、仅网页。自动是先走公开 API，不行再打开网页让页面自己的脚本去查。
- 每次回到前台会看 GitHub 最新 release。说明里的 `versionCode` 更高时才提示更新，可以勾选不再提示。
- 歌曲详情里可以一键补齐信息、封面、歌词。先按歌名打分，不够 60 分显示未找到，够了从最高的五首里选。文件里没有就直接写入；已经有内容会先问要不要覆盖。手动点下去才会改这一首歌。

在线源：netease、joox、bilibili。出处：GD音乐台(music.gdstudio.xyz)。

## 更新记录

versionCode: 32

- 手动补齐会下载封面或歌词，并写进你选的这一首歌。
- 文件里已经有信息、封面或歌词时，先问要不要覆盖。文件是空的就直接写入，不再说「信息已经齐全」。
- 补齐跟随获取方式：自动先走 API，API 不行再走网页。封面和歌词也一样。
- 下面这份说明会写进对应的 GitHub release，不再只改版本号。

## 免责声明

以下文字来自 GD 音乐台页面，写在这里供使用本项目时知悉：

- To report any unlawful activity or to protect your local authority, please contact: gdstudio@email.com
- Written by GD Studio. License: CC BY-NC 4.0
- This platform is for study purposes only. Do NOT use it commercially.
- 本站资源来自网络，仅限本人学习参考，严禁下载、传播或商用，如侵权请与我联系删除。继续使用将视为同意本声明。
- 若使用本站提供的 API，请注明出处「GD音乐台(music.gdstudio.xyz)」，尊重作者。

播放器本体的许可见 [LICENSE](LICENSE)。
