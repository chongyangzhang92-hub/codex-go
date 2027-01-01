# 模型服务入口与邀请奖励

用户从 [模型 API 控制台](https://api.solnext.app/go/) 登录，或在 Codex Go 内置模型服务里进入同一个看板。模型费率按单位展示，用量和余额以已入账记录为准。

## 下载服务端源码

安卓应用的编译不需要部署服务端。自建模型服务时请使用[与 Build 1129 配套的完整目录](https://github.com/chongyangzhang92-hub/codex-go/tree/4714b3b1d30caca79c8f737f9fb1b50cc6379e5c/scripts/model-portal)，其中包含邀请接口、结算任务、集成测试、数据库脚本和网页。

- 下载 [Build 1129 源码 ZIP](https://github.com/chongyangzhang92-hub/codex-go/archive/refs/tags/v0.3.9-build.1129.zip) 后解压，打开 `scripts/model-portal`。
- 如果已有完整 Git 克隆，在仓库根目录执行以下命令即可离线导出同一份源码。请在导出的目录中执行下文的服务端操作。

```sh
mkdir ../model-portal-1129 &&
  git archive 4714b3b1d30caca79c8f737f9fb1b50cc6379e5c:scripts/model-portal | tar -xf - -C ../model-portal-1129
```

仅构建网页时，在空目录执行 `node /path/to/model-portal/build_web.mjs`。主分支使用 Node.js 打包，生成的七个静态文件与 1129 服务端快照完全相同。

## 接入

- 在空目录执行 `python3 /path/to/model-portal/build_web.py` 生成静态文件。将 start.html 用于 /go/，另外六个文件部署在同一目录下。Sub2 用户前端按顺序加载 credit 和 external-keys 的样式与脚本。页面按站点和路径校验，自建实例需要同步更换站点及 API 地址，并配置 HTTPS、同源登录和控制台的一次性凭证交换。
- 数据库需要 Sub2 用户、充值与订单表。在隔离库核对字段与精度，创建非特权角色 go_ref_api，再由部署角色一次性执行 referral.sql。不要同时开启 Sub2 的另一套返利。为 referral.py 单独设置 PostgreSQL 环境或本地对等认证，使用该非特权角色。服务只监听本地回环地址。由反向代理转发 GET /go/referral 与 POST /go/referral/bind，保留 Host、Origin 和认证头，禁止缓存和记录请求正文。
- 首次充值前可绑定一次，受邀人以邀请列表中的直属关系为准。禁止自邀、换绑、循环关系和停用账号。只有直接邀请人获得奖励。

## 充值与退款核验

1. 经办人先独立核对支付宝到账流水、用户和兑换后本金。只给实付本金单独入账。赠金、补偿和活动余额分开登记，不加支付标记。
2. 在对应的 Sub2 已完成 admin_balance 记录备注中填写 `GO-PAY:<支付宝交易号>`。退款以负数单独记账，使用 `GO-REFUND:<退款交易号>:<原支付宝交易号>`。各交易号为 16 至 40 位数字。仅受信任的经办人能写入这些标记，系统不直接核验支付宝签名。
3. 定时以独立结算身份运行 settle.py。生产每 30 秒检查一次。没有备注字段时，经办人核验后可通过 settle.py --verified 的标准输入传递一行，依次为空格分隔的入账记录 ID、用户 ID、带正负号的精确美元本金、交易号，退款另附原支付交易号。禁止将该入口开放为用户接口。
4. 同一收据和支付流水只结算一次。绑定后每笔合规实付本金的 10% 入邀请人余额。部分退款按累计本金重算差额，全额退款冲回该笔奖励。异常或冲突需人工复核，不要重建收据。余额变更和奖励流水在同一事务提交。Redis 缓存更新失败可重试，配置仅从服务器 /etc/cgmodels/panel.env 读取。测试使用临时库，不调用支付和生产 Redis。

## 测试

在 Linux 上用普通用户执行 `python3 test_referral.py`。需 PostgreSQL 16 的 initdb、pg_ctl、psql 在 PATH 中，且 /usr/bin/psql 可用。测试会创建不监听 TCP 的临时实例并关闭它。

## 对话模型上线前的分组核对

在更换对话目录、调整 Sub2 分组、映射或计费时，先核对候选配置，再切换服务。用 Node.js 22 或更新版本执行。环境变量 `SOL_MODELS_CATALOG_FILE` 指向拟发布的目录文件，`SOL_SUB2_GROUP_ID` 取自该实例的服务配置。可分别用 `--catalog` 和 `--group` 明确指定。数据库连接使用只读账号与本地认证或 PG 服务文件，避免在命令行和日志里传递密钥。

```sh
cd scripts/model-portal
node --test check_managed_catalog.test.mjs
node check_managed_catalog.mjs
```

如果数据库主机只有 psql，可在有候选目录和 Node.js 的发布工作站执行以下 Bash 命令。设置 `DB_HOST` 为已配置 SSH 的数据库主机，远端的只读 PG 服务名在示例中为 `managed_ro`。管道传输受限的分组、映射别名及价格。不要把管道中间结果放进日志。

```bash
set -euo pipefail
: "${SOL_SUB2_GROUP_ID:?}" "${SOL_MODELS_CATALOG_FILE:?}" "${DB_HOST:?}"
node check_managed_catalog.mjs --print-sql |
  ssh -T -o BatchMode=yes "$DB_HOST" 'PGSERVICE=managed_ro psql -XqAtw -v ON_ERROR_STOP=1 -f -' |
  node check_managed_catalog.mjs --snapshot-stdin
```

脚本核对一个有效渠道、启用的分组白名单、可调度的 API 账户映射，以及输入、输出和缓存读取单价。对外的 `go-assistant` 对应分组内的 `go-flash-1214`。目录中已停用的项目、媒体模型和额外的公开别名不参加对话分组放行。

退出码 0 表示本次读取的配置一致，1 表示目录与分组有差异，2 表示输入、数据库连接或渠道结构无法核对。非零时保留正在运行的版本与既有访问限制，定位差异后重新检查。不要通过取消分组限制来消除报错。

检查只运行一次只读事务，不改数据库、不刷新缓存、不向模型发请求。调整分组后须复核已有连接，在隔离环境验证短答、工具调用及未开放型号被拒绝，最后核对正式分组的实际输出记录。CI 只运行离线测试，生产数据检查需在部署环境执行。

## 按上游型号核对覆盖范围

先从每个已授权上游取得完整的 `/v1/models` JSON，确认已取完所有分页。保留 `data[].id`，也可保留 `owned_by` 来核对同名记录。不要保存请求头或令牌。按已验证的路由，从在线配置导出开放的真实上游 ID 数组，另按待核验清单导出暂停的 ID 数组。两份均为 JSON 字符串数组，没有暂停型号时传 `[]`。开放清单应覆盖该上游的对话和媒体型号，使用实际目标 ID，排除其他来源的独立模型。暂停清单须有独立测试或授权依据，不能用上游与开放清单之差直接生成。

```sh
node --test check_upstream_inventory.test.mjs
node check_upstream_inventory.mjs \
  --upstream "$PWD/primary.json" --upstream "$PWD/secondary.json" \
  --open "$PWD/opened.json" --paused "$PWD/paused.json"
```

检查按完整 ID 匹配，保留大小写、命名空间和版本号。相同 ID 跨来源只计一次，出现归属冲突会报错。输出中的位置从 0 开始。退出码 0 表示每个型号恰好属于开放或暂停清单之一，1 表示遗漏、下架、重复、冲突等差异，2 表示参数或输入无效。脚本仅在本机读取文件，不连接网络。

上游列出型号不能证明该线路可调用。新增开放项之前，需要通过实际用户请求所经的协议转发、计费和响应结束校验。声明支持工具的型号要检验工具名及参数。图片和视频需要核对生成结果。区分无权限、型号未开通、短期限流、网络故障和输出不完整，保留暂停原因和复核时间。不要把不可用型号静默改成其他模型。
