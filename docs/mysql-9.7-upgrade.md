# 운영 MySQL 8.0 → 8.4 → 9.7 올리기

- **상태**: 준비됨, 운영에는 아직 실행하지 않았다(2026-12-31).
- **왜 9.7 인가**: 8.0 은 2026-04 에 지원이 끝났다. 9.7 은 장기 지원(LTS) 판이다. 26.x 는 몇 달마다 갈아타야 하는 innovation 판이라 운영 DB 에 쓰지 않는다.
- **왜 두 단계인가**: MySQL 은 LTS 를 건너뛰어 올릴 수 없다. 8.0 데이터를 9.7 로 바로 열면 `Cannot upgrade from 80046 to 90704` 로 뜨지 않는다(실측. 데이터는 상하지 않아 8.0 으로 다시 열린다).
- **되돌리기**: 한 번 올린 데이터 폴더는 옛 버전이 열지 못한다(`Cannot downgrade`, 실측). 되돌리는 길은 아래 3번에서 만드는 **볼륨 사본과 덤프**뿐이다.

## 순서

**DB 를 먼저 올리고, 그다음 main 에 머지한다.** 반대로 하면 배포가 `Check running MySQL` 에서 멈춘다. 서버 파일을 바꾸기 전에 멈추므로 서비스는 그대로 돈다.
DB 를 맞춘 뒤 실패한 배포를 다시 실행하면 된다.

지금 운영에 있는 앱(main b6f182f)도 9.7 에서 돈다(`mysqlTest` 71개 통과). DB 를 올린 뒤 배포까지 시간이 비어도 된다.

명령은 서버의 `ubuntu` 셸에서 실행한다. 비밀번호는 컨테이너 안의 환경 변수로만 읽으므로 화면과 명령 기록에 남지 않는다.

### 1. 도구 준비 (서비스 영향 없음)

아래를 붙여 넣으면 `~/mysql97.sh` 가 생긴다. **새 셸을 열 때마다 `. ~/mysql97.sh` 를 먼저 실행한다.**

```bash
cat > ~/mysql97.sh <<'EOF'
cd ~/harucut
umask 077
mkdir -p ~/backups
VOL=harucut_mysql-data

# 비밀번호는 컨테이너 안의 환경 변수에서만 읽는다 — 화면·명령 기록·서버의 프로세스 목록에 남지 않는다
q() { docker compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot "$@"' sh "$@" < /dev/null; }

# 행 수·체크섬·스키마를 파일로 남긴다: snap 이름
snap() {
  docker compose exec -T mysql sh -c '
    export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; m() { mysql -uroot -N "$@"; }
    list="from information_schema.tables where table_schema=\"$MYSQL_DATABASE\" and table_type=\"BASE TABLE\" order by table_name"
    m -e "select concat(\"select \",quote(table_name),\", count(*) from \`\",table_name,\"\`;\") $list" | m "$MYSQL_DATABASE"
    m -e "select concat(\"checksum table \`\",table_name,\"\`;\") $list" | m "$MYSQL_DATABASE"
    m information_schema -e "set session group_concat_max_len=100000;
      select table_name,ordinal_position,column_name,column_default,is_nullable,column_type,collation_name,extra from columns where table_schema=\"$MYSQL_DATABASE\" order by 1,2;
      select table_name,index_name,non_unique,group_concat(column_name order by seq_in_index) from statistics where table_schema=\"$MYSQL_DATABASE\" group by 1,2,3 order by 1,2;
      select table_name,constraint_name,referenced_table_name,unique_constraint_name,update_rule,delete_rule from referential_constraints where constraint_schema=\"$MYSQL_DATABASE\" order by 1,2;
      select constraint_name,check_clause from check_constraints where constraint_schema=\"$MYSQL_DATABASE\" order by 1;"
  ' < /dev/null > ~/backups/"$1".txt
  echo "$1: $(wc -l < ~/backups/"$1".txt)줄"
  [ -s ~/backups/"$1".txt ]
}

# 다음 버전으로 열기 전에는 천천히(완전히) 끈다
stop_mysql() {
  q -e "set global innodb_fast_shutdown=0" && docker compose stop -t 600 mysql
  docker compose logs --no-log-prefix --tail 5 mysql | grep -F "Shutdown complete" || { echo "!! 정상 종료가 아니다 — 멈추고 로그를 본다"; return 1; }
}

# 이미지를 바꿔 띄운다: use_mysql 8.4.13
use_mysql() {
  sed -i -E "s|^( *image: mysql:).*|\1$1|" compose.yml
  local t=$(date +%s)
  docker compose up -d --wait --wait-timeout 900 mysql || { echo "!! 뜨지 않았다 — 로그를 본다"; docker compose logs --no-log-prefix --tail 20 mysql; return 1; }
  echo "걸린 시간 $(( $(date +%s) - t ))초"
  docker compose exec -T mysql mysqld --version < /dev/null
  docker compose logs --no-log-prefix mysql | grep -E "MY-013381|MY-013386|\[ERROR\]"
  docker compose exec -T mysql mysqld --version < /dev/null | grep -qF "Ver $1 "
}

# 스키마와 데이터를 덤프한다: dump 이름
dump() {
  docker compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump -uroot --single-transaction --routines --triggers --events --hex-blob --no-tablespaces --set-gtid-purged=OFF "$MYSQL_DATABASE"' < /dev/null | gzip > ~/backups/"$1".sql.gz
  if zcat ~/backups/"$1".sql.gz | tail -n 1 | grep -q "Dump completed"; then ls -lh ~/backups/"$1".sql.gz; echo "덤프 끝까지 저장됨"; else echo "!! 덤프가 끊겼다 — 멈춘다"; return 1; fi
}

# 볼륨을 통째로 베낀다(DB 가 꺼져 있을 때만). 받는 쪽은 먼저 비운다: copy_volume 원본 사본
copy_volume() {
  if [ -n "$(docker compose ps -q --status running mysql)" ]; then echo "!! DB 가 켜져 있다 — stop_mysql 먼저"; return 1; fi
  if ! docker volume ls -q | grep -qx "$1"; then echo "!! 원본 볼륨 $1 이 없다"; return 1; fi
  docker run --rm -v "$1":/from:ro -v "$2":/to --entrypoint sh mysql:8.0 -c '
    [ -f /from/ibdata1 ] || { echo "!! 원본에 DB 데이터가 없다"; exit 1; }
    sum() { cd "$1" && find . -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum; }
    find /to -mindepth 1 -delete && cp -a /from/. /to/ && [ "$(sum /from)" = "$(sum /to)" ] && echo "사본 같음: $(du -sm /to | cut -f1)MB" || { echo "!! 사본이 다르다 — 멈춘다"; exit 1; }'
}

# 볼륨을 비운다. 9.7 사본(-97)이 있을 때만: empty_volume 볼륨
empty_volume() {
  docker volume ls -q | grep -qx "$1-97" || { echo "!! 사본 $1-97 이 없다 — 비우지 않는다"; return 1; }
  docker run --rm -v "$1":/d --entrypoint sh mysql:8.0 -c 'find /d -mindepth 1 -delete && echo 비움'
}

# 새로 만든 DB 에 덤프를 넣는다: load_dump 이름
load_dump() {
  # 첫 기동은 임시 서버로 초기화한 뒤 다시 뜬다. TCP 로 붙어야 진짜로 뜬 것이다
  until q -h127.0.0.1 -e "select 1" > /dev/null 2>&1; do sleep 2; done
  zcat ~/backups/"$1".sql.gz | docker compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot "$MYSQL_DATABASE"' && echo "넣음"
}

# 두 snap 이 같은지: same 이름1 이름2
same() { diff ~/backups/"$1".txt ~/backups/"$2".txt > /dev/null && [ -s ~/backups/"$1".txt ] && echo "같다: $1 = $2 (행 수·체크섬·스키마)" || { echo "!! 다르다 — diff ~/backups/$1.txt ~/backups/$2.txt"; return 1; }; }
EOF
. ~/mysql97.sh
```

### 2. 배포 전 확인 (서비스 영향 없음)

```bash
. ~/mysql97.sh
docker compose ps
docker compose exec -T mysql mysqld --version < /dev/null
q -e "select user, host, plugin from mysql.user"
q -e "select table_schema, round(sum(data_length+index_length)/1048576) mb from information_schema.tables group by 1"
q -e "xa recover"
docker run --rm -v $VOL:/d:ro --entrypoint du mysql:8.0 -sm /d
df -h /
free -m
```

| 볼 것 | 통과 | 아니면 |
|---|---|---|
| 버전 | `8.0.x` | 멈추고 이 문서를 다시 본다 |
| `root` 와 앱 계정(`.env` 의 `DB_USERNAME`)의 plugin | `caching_sha2_password` | `mysql_native_password` 면 멈춘다. 9.x 에는 이 방식이 없어 앱이 접속하지 못한다 |
| `xa recover` | 빈 결과 | 남은 트랜잭션을 먼저 정리한다 |
| 디스크 여유 | 데이터 크기 × 3 + 3GB 이상 | 모자라면 멈춘다. 이미지 두 개가 약 2.2GB, 볼륨 사본과 덤프가 나머지다 |

이미지를 미리 받아 둔다. 서비스가 멈춘 동안 내려받기를 기다리지 않기 위해서다.

```bash
docker pull -q mysql:8.4.13
docker pull -q mysql:9.7.4
```

### 3. 멈추고 백업 (여기서부터 서비스가 멈춘다)

```bash
. ~/mysql97.sh
date
cp compose.yml ~/backups/compose.yml.before-mysql97
docker compose stop app && snap before && dump before && stop_mysql && copy_volume $VOL ${VOL}-80 && echo "3번 끝"
```

`3번 끝` 이 찍혀야 다음으로 간다. 아니면 `docker compose up -d` 로 8.0 을 다시 띄우고 멈춘다. 이때까지는 아무것도 바뀌지 않았다.

### 4. 8.4 로

새 `compose.yml` 을 받는다. 배포가 복사할 파일과 같은 것이라, 나중에 배포가 DB 를 또 다시 만들지 않는다.

```bash
. ~/mysql97.sh
curl -fsSL https://raw.githubusercontent.com/harucut/Harucut/develop/deploy/prod/compose.yml -o compose.yml
grep -E "image:|innodb-log-buffer" compose.yml
use_mysql 8.4.13 && snap after-8.4 && same before after-8.4 && stop_mysql && echo "4번 끝"
```

`Server upgrade from '80046' to '80413' completed`(앞 숫자는 지금 버전)와 `4번 끝` 이 찍혀야 다음으로 간다. 아니면 「되돌리기 가」로 간다.

### 5. 9.7 로

```bash
. ~/mysql97.sh
use_mysql 9.7.4 && snap after-9.7 && same before after-9.7 && echo "5번 끝"
docker stats --no-stream --format '{{.Name}} {{.MemUsage}}'
```

`Server upgrade from '80413' to '90704' completed` 와 `5번 끝` 이 찍혀야 한다. 아니면 「되돌리기 가」로 간다.

### 6. 앱을 다시 켠다

```bash
. ~/mysql97.sh
docker compose up -d --wait --wait-timeout 300 redis app
for i in $(seq 1 60); do docker compose exec -T app wget -qO- http://127.0.0.1:8081/actuator/health < /dev/null 2> /dev/null && break; sleep 3; done
date
docker compose logs --since 10m --no-log-prefix app | grep -cE " ERROR "
```

Redis 도 이때 7.4.12 로 바뀐다. 로그인 정보는 이어진다. **`docker compose down` 은 쓰지 않는다** — Redis 데이터가 끊겨 모두 로그아웃된다.

사이트에서 로그인, 사진 업로드, 합성을 한 번씩 확인한다. 그 뒤 main 에 머지해 배포한다.

### 7. 며칠 뒤 정리

문제가 없으면 사본을 지운다(덤프는 남긴다). 그 뒤로는 덤프로만 되돌릴 수 있다.

```bash
docker volume rm harucut_mysql-data-80
```

저장소에서는 `build.gradle` 의 MySQL 드라이버 묶음과 `dependabot.yml` 의 드라이버 ignore 를 지운다(그러면 26.x 로 올라간다).

## 되돌리기

### 가. 올린 뒤 새로 쌓인 데이터가 없을 때 — 볼륨 사본으로

3~5번에서 실패했거나 앱을 켜기 전이면 이 방법이다.

```bash
. ~/mysql97.sh
docker compose stop app mysql
docker compose rm -f mysql
copy_volume ${VOL}-80 $VOL && cp ~/backups/compose.yml.before-mysql97 compose.yml && docker compose up -d --wait --wait-timeout 300 mysql && snap restored && same before restored && docker compose up -d app
```

### 나. 앱을 켠 뒤라 새 데이터를 지켜야 할 때 — 9.7 에서 뜬 덤프로

```bash
. ~/mysql97.sh
docker compose stop app
snap latest && dump latest && stop_mysql && copy_volume $VOL ${VOL}-97 && docker compose rm -f mysql && empty_volume $VOL && echo "비우기까지 끝"
cp ~/backups/compose.yml.before-mysql97 compose.yml
docker compose up -d --wait --wait-timeout 300 mysql && load_dump latest && snap reloaded && same latest reloaded && docker compose up -d app
```

되돌린 뒤에는 저장소(9.7)와 서버(8.0)의 계열이 달라 배포가 멈춘다. 앱을 배포해야 하면 저장소의 `deploy/prod/compose.yml` 도 8.0 으로 되돌린다. 새 앱도 8.0 에서 돈다(드라이버 9.7.0).

## 연습 결과 (2026-12-31, 로컬)

운영 compose 를 그대로 쓰고(이름·포트만 바꿈) 이 문서의 명령을 뽑아 돌렸다. 앱은 지금 운영 버전(main b6f182f), 자료는 모든 표에 4,000행씩(데이터 폴더 750MB). 운영은 이보다 훨씬 작다.

| 확인한 것 | 결과 |
|---|---|
| 8.0 → 8.4 → 9.7 뒤 데이터 | 52개 표의 행 수·`CHECKSUM TABLE`·열·인덱스·외래 키·CHECK 가 모두 같다. 2만 행씩(2.4GB)일 때도 같았다 |
| 버전을 올리는 데 걸린 시간 | 8.4 로 6초, 9.7 로 5초(2.4GB 일 때도 같다) |
| 서비스가 멈춘 시간 | 44초(3번 시작부터 앱 정상까지) |
| 되돌리기 가 | 33초, 자료 같음 |
| 되돌리기 나 | 52초, 9.7 에서 새로 쓴 행까지 같음 |
| 올린 뒤 새 앱 배포 | 정상. 배포가 DB 컨테이너를 다시 만들지 않는다 |

**운영에서 멈추는 시간은 5~10분으로 잡는다.** 서버가 느려 앱 기동과 파일 복사가 더 걸린다. 운영 서버에서 잰 값은 아니다.

메모리(되돌려받을 수 없는 anon 최고치, 스왑 없음, 750MB 자료):

| | 앱 유휴 | 동시 10개 | 동시 30개 | 덤프 |
|---|---|---|---|---|
| 8.0, 상한 350MB | 177 | 244 | 268 | 325 |
| 9.7 기본값, 상한 350MB | 224 | 294 | 328 | **강제 종료** |
| 9.7 + 로그 버퍼 16MB, 상한 350MB | 177 | 249 | 278 | **강제 종료** |
| 9.7 + 로그 버퍼 16MB, 상한 450MB (채택) | 177 | 247 | 279 | 353 |

평소에는 8.0 과 같다. 9.7 에서 덤프를 뜰 때만 350MB 를 넘으므로 상한을 450MB 로 올렸다. 세 컨테이너의 상한 합은 1450MB 로 서버 메모리 1905MB 안이다.

**확인하지 못한 것**: 운영 서버(x86, t3.small)에서의 시간과 메모리(연습은 arm 맥), 운영 계정의 실제 인증 방식과 디스크 여유(2번에서 본다).

## 호환성 확인

- **시험**: `mysqlTest` 71개가 9.7.4 와 8.4.13 에서 통과했다. 시험은 운영 compose 에 적힌 이미지로 돈다.
- **MySQL Shell 업그레이드 검사**: 8.0 → 8.4 오류 0건. 외래 키, 인증 방식, 열 정의에 문제가 없다. 8.4 → 9.7 도 오류 0건이다.
- **그대로인 것**: `sql_mode`, 격리 수준(`REPEATABLE-READ`), 테이블 이름 대소문자, 문자셋·정렬 옵션. 운영 compose 의 옵션은 9.7 에서도 모두 유효하다.
- **예약어**: `external`, `library`, `qualify`, `tablesample` 이 새로 예약됐다. 우리 테이블·열·쿼리에는 없다.
- **바뀐 기본값**: `innodb_log_buffer_size` 가 16MB → 64MB 라 compose 에 8.0 때 값(16MB)을 적었다. 9.7 은 GTID 가 기본으로 켜진다. 덤프를 8.0 에 넣을 수 있게 `--set-gtid-purged=OFF` 로 뜬다.
- **성능 스키마**: `--performance-schema=OFF` 를 빼면 상한 350MB 에서 9.7 과 8.0 이 모두 기동 중에 죽는다(종료 코드 137, 실측).
- **Flyway**: 기동할 때마다 `MySQL 9.7 which is newer than the version Flyway has been verified with ... 9.4` 경고가 찍힌다. 최신 소스도 9.4 라 Flyway 를 올려도 없어지지 않는다. migration 46개는 9.7 에서 모두 적용된다.

## 로컬 DB

로컬과 측정용 compose 는 새 볼륨(`harucut-mysql97-data`)으로 시작한다. 옛 8.0 데이터는 `harucut-mysql-data` 볼륨에 그대로 있다. 옮기려면 **새 compose 를 받기 전에** 8.0 이 떠 있을 때 덤프를 뜬다.

```bash
docker exec harucut-mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqldump -uroot --single-transaction --set-gtid-purged=OFF "$MYSQL_DATABASE"' > ~/harucut-local.sql
docker compose up -d --wait mysql
docker exec -i harucut-mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot "$MYSQL_DATABASE"' < ~/harucut-local.sql
```
