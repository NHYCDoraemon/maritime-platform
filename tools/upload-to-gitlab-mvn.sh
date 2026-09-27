#!/usr/bin/env bash
# =============================================================================
# upload-to-gitlab-mvn.sh — 把本机 ~/.m2 里的 com.maritime.platform 平台件
# 批量 PUT 到内网 GitLab maven 包仓库 (projects/3/packages/maven)。
#
# 使用时机:
#   1) 平台源码升级 (bump 版本号) 后, 消费者 (process-engine / iam-center /
#      todo-center / nav-assure-service) 的 CI 需要解析新版本平台件时;
#   2) 内网 GitLab maven 包被清理后重建。
#
# 用法:
#   ./tools/upload-to-gitlab-mvn.sh <version> [gitlab-base-url] [user]
#   例: ./tools/upload-to-gitlab-mvn.sh 1.0.13
#
# 认证:
#   优先环境变量 GITLAB_MAVEN_PAT; 否则从 ~/.m2/settings.xml 中
#   <server><id>gitlab-maven</id> 的 username/password 读取。
#
# 前置: 先在本目录执行
#   mvn -B -ntp -DskipTests install
# 让 ~/.m2/repository/com/maritime/platform 下有目标版本的 pom + jar。
#
# 幂等: 重复 PUT 同版本同文件 = 覆盖, 可安全重跑。
# =============================================================================
set -euo pipefail

VERSION="${1:?用法: $0 <version> [gitlab-base-url] [user]}"
BASE_URL="${2:-https://gitlab.tozoa.com.cn/api/v4/projects/2/packages/maven}"
AUTH_USER="${3:-}"

# 仓库根 = maven 实际 localRepository (本地默认 ~/.m2/repository;
# CI 里由 -Dmaven.repo.local 改到 /builds/.../.m2, 不能写死 $HOME)。
# 允许 REPO_ROOT 显式覆盖; 否则问 maven, 最后回退 $HOME/.m2/repository。
LOCAL_REPO=""
if command -v mvn >/dev/null 2>&1; then
  LOCAL_REPO=$(mvn -B -q -DforceStdout help:evaluate -Dexpression=settings.localRepository 2>/dev/null | tail -1)
fi
REPO_ROOT="${REPO_ROOT:-${LOCAL_REPO:-$HOME/.m2/repository}/com/maritime/platform}"
# rel 前缀 = localRepository 目录 (REPO_ROOT 去掉 /com/maritime/platform)
LOCAL_REPO_DIR="${REPO_ROOT%/com/maritime/platform}"
SETTINGS="$HOME/.m2/settings.xml"
echo "REPO_ROOT=$REPO_ROOT (version=$VERSION)"

# --- 认证 ---
if [[ -n "${GITLAB_MAVEN_PAT:-}" ]]; then
  TOKEN="$GITLAB_MAVEN_PAT"
  AUTH_USER="${AUTH_USER:-root}"
else
  # 从 settings.xml 的 gitlab-maven server 读取 (不打印明文)
  read -r AUTH_USER TOKEN < <(python3 - "$SETTINGS" <<'PY'
import re, sys
s = open(sys.argv[1], encoding="utf-8").read()
m = re.search(
    r"<server>\s*<id>gitlab-maven</id>\s*"
    r"<username>(?P<u>.*?)</username>\s*"
    r"<password>(?P<p>.*?)</password>", s, re.S)
if not m:
    sys.stderr.write(
        "settings.xml 里没找到 <server><id>gitlab-maven</id> 的凭据。\n"
        "请配置 server, 或改用环境变量 GITLAB_MAVEN_PAT。\n")
    sys.exit(1)
print(m.group("u"), m.group("p"))
PY
  )
fi
[[ -n "$AUTH_USER" && -n "$TOKEN" ]] || { echo "缺少用户名/令牌" >&2; exit 1; }

# --- 收集并上传 ---
if ! find "$REPO_ROOT" -maxdepth 2 -type d -name "$VERSION" 2>/dev/null | grep -q .; then
  echo "错误: $REPO_ROOT 下没有版本 $VERSION 的平台件。" >&2
  echo "请先执行: mvn -B -ntp -DskipTests install" >&2
  exit 1
fi

count=0
while IFS= read -r -d '' f; do
  rel="${f#"$LOCAL_REPO_DIR/"}"   # com/maritime/platform/<artifact>/<version>/<file>
  echo "PUT $rel"
  curl -fSs --fail -u "$AUTH_USER:$TOKEN" \
    -X PUT --data-binary "@${f}" "$BASE_URL/$rel"
  count=$((count + 1))
done < <(find "$REPO_ROOT" -path "*/${VERSION}/*" \
  \( -name '*.pom' -o -name '*.jar' \) -print0 | sort -z)

if [[ $count -eq 0 ]]; then
  echo "错误: 版本 $VERSION 下没有找到任何 pom/jar。" >&2
  exit 1
fi

echo "完成: 已上传 $count 个构件 (version=$VERSION) -> $BASE_URL"
echo "验证: curl -s -u \"$AUTH_USER:****\" -o /dev/null -w '%{http_code}\\n' \\" \
  "$BASE_URL/com/maritime/platform/platform-bom/$VERSION/platform-bom-$VERSION.pom"
