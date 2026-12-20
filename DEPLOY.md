# 部署到韩国 VPS（arm64）

单容器，只绑 `127.0.0.1:8790`，经现有 Caddy 反代对外。预计占用：
镜像约 400–600MB（JRE+KataGo+权重），运行内存约 500MB–1GB。

## 0. 部署前检查

```bash
ss -tlnp | grep 8790     # 应无输出；有占用就改 docker-compose.yml 里 ports 左边的数，并同步改 Caddy 片段
uname -m                 # 应为 aarch64
df -h .                  # 编译 KataGo 需要几 GB 临时空间
```

## 1. 上传解压

把 `peilian-qipan-web-pack.zip` 传到 VPS 后：

```bash
mkdir -p ~/qipan && cd ~/qipan
unzip -o ~/peilian-qipan-web-pack.zip
ls   # 应看到 Dockerfile docker-compose.yml src web config 等
```

## 2. 构建并启动（首次 build 慢，属正常）

```bash
cd ~/qipan
docker compose up -d --build
```

⚠️ **首次 build 要从源码编译 KataGo**（官方没有 linux arm64 预编译包），
4 核机器预计 **10–25 分钟**，期间 CPU 拉满；还要下载 B10 权重（14MB）
和 Rapfi 二进制。之后重建有缓存，秒级。build 中途不要 Ctrl-C，
断了重跑同一条命令即可续用缓存层。

```bash
docker compose ps
docker compose logs -f --tail 20   # 看到 listening on :8790 即起来了，Ctrl-C 退出看日志
bash test.sh                       # 冒烟测试，围棋首手等模型加载可能几十秒
```

`test.sh` 全部 OK 再继续。围棋 FAIL 先看 `docker compose logs` 和
容器内 `/tmp/katago-stderr.log`：`docker compose exec qipan cat /tmp/katago-stderr.log`。

## 3. DNS + Caddy

1. 给 `qipan.xmix.one` 加 A 记录指向韩国 VPS。
2. 把 `Caddyfile.snippet` 的内容加进 Caddyfile（想加口令就按注释生成
   `caddy hash-password` 哈希后取消 basic_auth 注释；公开访问前建议加上，
   否则任何人都能用你的 CPU 下棋）。
3. `caddy reload`（或按你现有方式重载），浏览器打开 https://qipan.xmix.one
   六个游戏各下一手验证，手机上也试一下触控。

## 更新

新版 zip 到手后，**先备份再覆盖**：

```bash
cd ~/qipan && cp -r . ../qipan.bak-$(date +%F)   # 备份旧包
unzip -o ~/peilian-qipan-web-pack.zip
docker compose up -d --build
bash test.sh
```

## 回滚

```bash
cd ~/qipan.bak-<日期> && docker compose up -d --build
```

## 删除干净

```bash
cd ~/qipan
docker compose down --rmi local   # 删容器+本地构建镜像
cd ~ && rm -rf ~/qipan            # 删部署目录
# 再删 Caddyfile 里的 qipan.xmix.one 段并 reload，DNS 记录按需删
```

本服务无数据卷、无数据库，删完不留残留。

## 常见问题

- **围棋第一手等很久**：KataGo 懒启动+加载 B10 模型，首手几十秒正常，
  之后普通档约 1–3 秒/手。容器重启后首手同样要等。
- **build 卡在 git clone / 下载权重**：韩国机到 GitHub 的网络问题，
  重跑 `docker compose up -d --build`，已完成的层会走缓存。
- **五子棋显示「内置AI」而非 Rapfi**：非 arm64 机器没有 Rapfi 二进制，
  或 13/19 路（Rapfi 只支持 15 路），属预期降级。
- **象棋强档慢**：约 6 秒封顶是设计值；嫌慢用普通档（约 2 秒）。
