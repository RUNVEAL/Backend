# Changelog

형식은 [Keep a Changelog](https://keepachangelog.com/ko/1.1.0/), 버전 기준은 [AGENTS.md](AGENTS.md#버전과-릴리즈)를 따른다.

## [Unreleased]

## [1.0.0] - 2026-12-27

### 추가
- Google Cloud Run 서버, 자동 배포

### 변경
- 서버 대기 메모리(힙) 603MB → 150MB
- 추천과 매칭의 처리 자리 분리
- 지도 2026-12-01 버전 적용

### 수정
- 서로 다른 길에 같은 번호가 붙는 문제
- 걸어서 갈 수 없는 길이 탐험률에 포함되는 문제
