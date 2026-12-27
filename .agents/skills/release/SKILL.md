---
name: release
description: 백엔드 버전 시작과 릴리즈. 마일스톤·이슈 생성, 버전 확정, CHANGELOG 정리, develop→main 머지, Cloud Run 배포 확인, annotated 태그, GitHub Release 생성까지. "릴리즈", "릴리스", "release", "1.1.0 시작하자", "버전 올려", "태그 달아", "1.1.0 내보내자" 요청 시 사용. 일반 PR 머지에는 사용하지 않는다.
---

# 릴리즈

버전 기준은 `AGENTS.md`의 "버전과 릴리즈"다. 충돌하면 그쪽이 우선이다.

## 규칙

1. **`main` 머지 = 운영 배포.** 머지 전에 사용자에게 확인받는다.
2. **태그는 배포가 성공한 뒤 `main`에만** 단다. 태그 = 실제로 나간 버전.
3. 태그는 annotated(`-a`), `v` 접두사.
4. 버전은 `build.gradle`의 `version` 한 곳에만 적는다.
5. 사용자가 버전을 말하지 않았으면 이슈의 "앱 수정" 칸을 근거로 후보를 제안하고 묻는다.

## 버전 시작

1. 마일스톤 생성: `gh api repos/RUNVEAL/Backend/milestones -f title=1.1.0`
2. 이슈 초안을 사용자에게 보여 주고, 확인받은 뒤 만든다. 양식은 `.github/ISSUE_TEMPLATE/`.
   `gh issue create -R RUNVEAL/Backend --title "feat(route): ..." --label enhancement --milestone 1.1.0 --body-file <파일>`
   - 이슈 하나 = 1~3일 크기. 완료 조건 하나 = 확인할 수 있는 동작 하나.
   - 공개 저장소다. 사용자 좌표·비밀값·비용을 적지 않는다.
3. 이슈마다 `develop`에서 `feature/<이슈>-<요약>` 또는 `fix/<이슈>-<요약>` 브랜치. PR 본문에 `Closes #<이슈>`.

## 릴리즈

### 1. 확인

```bash
gh issue list -R RUNVEAL/Backend --milestone 1.1.0 --state open
```

열린 이슈가 있으면 멈추고 목록을 보여 준다. 끝내거나 다음 마일스톤으로 옮긴 뒤 진행한다.

### 2. 버전과 CHANGELOG

`develop`에서 `chore/release-1.1.0` 브랜치를 만든다.

- `build.gradle`의 `version = '1.1.0'`
- `CHANGELOG.md`의 `[Unreleased]` 내용을 `[1.1.0] - YYYY-MM-DD`로 내린다. 날짜는 `date +%F`로 조회한다.
- `추가`·`변경`·`수정`·`삭제` 중 해당하는 것만 쓴다. 커밋 메시지를 옮기지 않고, 달라진 점을 쉬운 말로 쓴다.

커밋은 `chore(release): 1.1.0`. `develop`으로 PR을 열고 CI 통과 후 머지한다.

### 3. main 머지

```bash
gh pr create -R RUNVEAL/Backend -B main -H develop --title "release: 1.1.0" --body-file <CHANGELOG 해당 절>
gh pr merge <번호> -R RUNVEAL/Backend --merge     # squash 금지, develop 삭제 금지
```

### 4. 배포 확인

```bash
gh run list -R RUNVEAL/Backend -w deploy.yml -L 1
gh run watch <run id> -R RUNVEAL/Backend --exit-status
curl -s <서버 주소>/api/v1/meta      # "build" 가 1.1.0- 으로 시작해야 한다
```

실패하면 태그를 달지 않는다. 이전 서버가 계속 요청을 받는다. 원인을 고쳐 `develop` → `main`을 다시 머지한다.

### 5. 태그와 Release

```bash
git fetch origin
git tag -a v1.1.0 -m "1.1.0 — <한 줄 요약>" <배포된 main 머지 커밋>
git push origin v1.1.0
awk '/^## \[1.1.0\]/{f=1;next} /^## \[/{f=0} f' CHANGELOG.md > <파일>
gh release create v1.1.0 -R RUNVEAL/Backend --verify-tag --title "1.1.0 — <한 줄 요약>" --notes-file <파일>
```

마일스톤을 닫는다: `gh api -X PATCH repos/RUNVEAL/Backend/milestones/<번호> -f state=closed`

### 6. 보고

버전, Release 링크, 배포된 서버의 `build` 값을 알린다.

## 핫픽스

운영에 문제가 있고 `develop`에 아직 내보내지 않을 작업이 있을 때만 쓴다.

1. `main`에서 `hotfix/1.0.1` 브랜치. 수정, 버전, CHANGELOG를 같이 커밋한다.
2. `main`으로 PR → 머지 → 배포 확인 → 태그와 Release.
3. **`main`을 `develop`으로 다시 머지한다.** 빼먹으면 다음 릴리즈에서 같은 버그가 되살아난다.
