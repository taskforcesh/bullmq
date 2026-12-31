## [6.9.12](https://github.com/taskforcesh/bullmq/compare/v6.9.11...v6.9.12) (2026-12-31)

### Bug Fixes

* **deps:** remediate Vanta vulnerabilities ([#5523](https://github.com/taskforcesh/bullmq/issues/5523)) ([f17c6c6](https://github.com/taskforcesh/bullmq/commit/f17c6c619f4b873d0ebd9ef5580df2efb8161dbf)), closes [#701](https://github.com/taskforcesh/bullmq/issues/701) [#706](https://github.com/taskforcesh/bullmq/issues/706) [#708](https://github.com/taskforcesh/bullmq/issues/708) [#711](https://github.com/taskforcesh/bullmq/issues/711) [#714](https://github.com/taskforcesh/bullmq/issues/714) [#717](https://github.com/taskforcesh/bullmq/issues/717) [#720](https://github.com/taskforcesh/bullmq/issues/720) [#723](https://github.com/taskforcesh/bullmq/issues/723) [#726](https://github.com/taskforcesh/bullmq/issues/726) [728-#741](https://github.com/728-/issues/741), references [#699](https://github.com/taskforcesh/bullmq/issues/699) [#700](https://github.com/taskforcesh/bullmq/issues/700) [702-#705](https://github.com/702-/issues/705) [#707](https://github.com/taskforcesh/bullmq/issues/707) [#709](https://github.com/taskforcesh/bullmq/issues/709) [#710](https://github.com/taskforcesh/bullmq/issues/710) [#712](https://github.com/taskforcesh/bullmq/issues/712) [#713](https://github.com/taskforcesh/bullmq/issues/713) [#715](https://github.com/taskforcesh/bullmq/issues/715) [#716](https://github.com/taskforcesh/bullmq/issues/716) [#718](https://github.com/taskforcesh/bullmq/issues/718) [#719](https://github.com/taskforcesh/bullmq/issues/719) [#721](https://github.com/taskforcesh/bullmq/issues/721) [#722](https://github.com/taskforcesh/bullmq/issues/722) [#724](https://github.com/taskforcesh/bullmq/issues/724) [#725](https://github.com/taskforcesh/bullmq/issues/725) [#727](https://github.com/taskforcesh/bullmq/issues/727)

## [6.9.11](https://github.com/taskforcesh/bullmq/compare/v6.9.10...v6.9.11) (2026-12-30)

### Bug Fixes

* **queue:** keep priority when promoting or retrying jobs in bulk (python) (php) (rust) (dotnet) (golang) ([#5057](https://github.com/taskforcesh/bullmq/issues/5057)) ([4586d4d](https://github.com/taskforcesh/bullmq/commit/4586d4d20ec57d4398c000e4d79c0275f7a80435)), closes [#5056](https://github.com/taskforcesh/bullmq/issues/5056)

## [6.9.10](https://github.com/taskforcesh/bullmq/compare/v6.9.9...v6.9.10) (2026-12-30)

### Bug Fixes

* **flow:** reject default deduplication options on nodes with children ([#5481](https://github.com/taskforcesh/bullmq/issues/5481)) ([bf80239](https://github.com/taskforcesh/bullmq/commit/bf8023908f0a1e94c0750c44713bf2d991890afa))

## [6.9.9](https://github.com/taskforcesh/bullmq/compare/v6.9.8...v6.9.9) (2026-12-30)

### Bug Fixes

* **deps:** remediate Vanta vulnerabilities ([#5494](https://github.com/taskforcesh/bullmq/issues/5494)) ([9b196a6](https://github.com/taskforcesh/bullmq/commit/9b196a6306997c0d314d14f75e86a92bc52963b9)), closes [#701](https://github.com/taskforcesh/bullmq/issues/701) [#706](https://github.com/taskforcesh/bullmq/issues/706) [#708](https://github.com/taskforcesh/bullmq/issues/708) [#711](https://github.com/taskforcesh/bullmq/issues/711) [#714](https://github.com/taskforcesh/bullmq/issues/714) [#717](https://github.com/taskforcesh/bullmq/issues/717) [#720](https://github.com/taskforcesh/bullmq/issues/720) [#723](https://github.com/taskforcesh/bullmq/issues/723) [#726](https://github.com/taskforcesh/bullmq/issues/726), references [#699](https://github.com/taskforcesh/bullmq/issues/699) [#700](https://github.com/taskforcesh/bullmq/issues/700) [702-#705](https://github.com/702-/issues/705) [#707](https://github.com/taskforcesh/bullmq/issues/707) [#709](https://github.com/taskforcesh/bullmq/issues/709) [#710](https://github.com/taskforcesh/bullmq/issues/710) [#712](https://github.com/taskforcesh/bullmq/issues/712) [#713](https://github.com/taskforcesh/bullmq/issues/713) [#715](https://github.com/taskforcesh/bullmq/issues/715) [#716](https://github.com/taskforcesh/bullmq/issues/716) [#718](https://github.com/taskforcesh/bullmq/issues/718) [#719](https://github.com/taskforcesh/bullmq/issues/719) [#721](https://github.com/taskforcesh/bullmq/issues/721) [#722](https://github.com/taskforcesh/bullmq/issues/722) [#724](https://github.com/taskforcesh/bullmq/issues/724) [#725](https://github.com/taskforcesh/bullmq/issues/725) [#727](https://github.com/taskforcesh/bullmq/issues/727)

## [6.9.8](https://github.com/taskforcesh/bullmq/compare/v6.9.7...v6.9.8) (2026-12-29)

### Bug Fixes

* **postgres:** serialize job scheduler functions per scheduler in the database ([#5395](https://github.com/taskforcesh/bullmq/issues/5395)) ([aea9cee](https://github.com/taskforcesh/bullmq/commit/aea9cee577ca8316f555977e0d2ec8dc7a3dab5e))

## [6.9.7](https://github.com/taskforcesh/bullmq/compare/v6.9.6...v6.9.7) (2026-12-29)

### Bug Fixes

* **job:** reject custom job ids that match queue key names ([#5474](https://github.com/taskforcesh/bullmq/issues/5474)) ([744699b](https://github.com/taskforcesh/bullmq/commit/744699b5d06561a913bdb7d7710ed6d259076b6d))

## [6.9.6](https://github.com/taskforcesh/bullmq/compare/v6.9.5...v6.9.6) (2026-12-29)

### Bug Fixes

* **worker:** fail the job when a processor rejects with a non-Error value ([#5457](https://github.com/taskforcesh/bullmq/issues/5457)) ([fafbf23](https://github.com/taskforcesh/bullmq/commit/fafbf23d1a92e1ba4526a8621c31b0bccea2d02c))

## [6.9.5](https://github.com/taskforcesh/bullmq/compare/v6.9.4...v6.9.5) (2026-12-29)

### Bug Fixes

* **job:** reject waitUntilFinished when readiness or status checks fail ([#5438](https://github.com/taskforcesh/bullmq/issues/5438)) ([5a60779](https://github.com/taskforcesh/bullmq/commit/5a607793f078c958f4c65e704030b3990d022393)), closes [#5436](https://github.com/taskforcesh/bullmq/issues/5436)

## [6.9.4](https://github.com/taskforcesh/bullmq/compare/v6.9.3...v6.9.4) (2026-12-29)

### Bug Fixes

* **flow-producer:** propagate telemetry context to nodes without opts ([#5421](https://github.com/taskforcesh/bullmq/issues/5421)) ([b440bd4](https://github.com/taskforcesh/bullmq/commit/b440bd4e7cd7cb037d45ca69e6253a19aeab00da))

## [6.9.3](https://github.com/taskforcesh/bullmq/compare/v6.9.2...v6.9.3) (2026-12-26)

### Bug Fixes

* **deps:** update security patches [node] [security] ([#5413](https://github.com/taskforcesh/bullmq/issues/5413)) ([4c918c5](https://github.com/taskforcesh/bullmq/commit/4c918c5ec9df24d1c0f8d2331015b53d40f4bace))

## [6.9.2](https://github.com/taskforcesh/bullmq/compare/v6.9.1...v6.9.2) (2026-12-25)

### Bug Fixes

* **worker:** always use 0.002 as minimum block timeout fixes [#3516](https://github.com/taskforcesh/bullmq/issues/3516) ([#5149](https://github.com/taskforcesh/bullmq/issues/5149)) ([ecd760c](https://github.com/taskforcesh/bullmq/commit/ecd760ccd46916d632ccd0fec7ddca1fcf484c72))

## [6.9.1](https://github.com/taskforcesh/bullmq/compare/v6.9.0...v6.9.1) (2026-12-23)


### Bug Fixes

* **deps:** remediate Vanta vulnerabilities ([#5407](https://github.com/taskforcesh/bullmq/issues/5407)) ([b61829c](https://github.com/taskforcesh/bullmq/commit/b61829c77d311bb177b00d0408e0ef75b6167cc6)), closes [#701](https://github.com/taskforcesh/bullmq/issues/701) [#706](https://github.com/taskforcesh/bullmq/issues/706) [#699](https://github.com/taskforcesh/bullmq/issues/699) [#700](https://github.com/taskforcesh/bullmq/issues/700) [702-#705](https://github.com/702-/issues/705)

# [6.9.0](https://github.com/taskforcesh/bullmq/compare/v6.8.0...v6.9.0) (2026-12-19)


### Features

* **metrics:** mesure job addition rate ([#5339](https://github.com/taskforcesh/bullmq/issues/5339)) ([5490951](https://github.com/taskforcesh/bullmq/commit/54909514a343ac7f3be84fc1fde4b09e235c6f62))

# [6.8.0](https://github.com/taskforcesh/bullmq/compare/v6.7.16...v6.8.0) (2026-12-19)


### Bug Fixes

* **worker:** keep lock renewal for re-run when earlier run finishes (python) (elixir) ([#5296](https://github.com/taskforcesh/bullmq/issues/5296)) ([6d828cc](https://github.com/taskforcesh/bullmq/commit/6d828cc1a6c0cda4776ebdf7741d5b15f4bb0dbf))


### Features

* **backend:** allow extending the Redis backend and connection ([#5358](https://github.com/taskforcesh/bullmq/issues/5358)) ([b48fae9](https://github.com/taskforcesh/bullmq/commit/b48fae90bab4a1dede9ee0ba8dd1bce97dc4b4e2))

## [6.7.16](https://github.com/taskforcesh/bullmq/compare/v6.7.15...v6.7.16) (2026-12-18)


### Bug Fixes

* **deps:** remediate Vanta vulnerabilities ([#5346](https://github.com/taskforcesh/bullmq/issues/5346)) ([ee008a7](https://github.com/taskforcesh/bullmq/commit/ee008a781fbed509c7ae3392f196eff5acde1b1a)), closes [#5345](https://github.com/taskforcesh/bullmq/issues/5345)

## [6.7.15](https://github.com/taskforcesh/bullmq/compare/v6.7.14...v6.7.15) (2026-12-16)


### Bug Fixes

* **rate-limit:** use global duration over worker limiter (python) (elixir) (rust) (dotnet) (golang) ([#5330](https://github.com/taskforcesh/bullmq/issues/5330)) ([d4d5367](https://github.com/taskforcesh/bullmq/commit/d4d536705f40f6d7da6b83e1cebd3d00c8174c6f))

## [6.7.14](https://github.com/taskforcesh/bullmq/compare/v6.7.13...v6.7.14) (2026-12-12)


### Bug Fixes

* **queue-events:** ignore unsupported CLIENT command errors from node-redis ([#5269](https://github.com/taskforcesh/bullmq/issues/5269)) ([bc85a7e](https://github.com/taskforcesh/bullmq/commit/bc85a7e3880e6f6e28627964b96adc47a38ee17b))

## [6.7.13](https://github.com/taskforcesh/bullmq/compare/v6.7.12...v6.7.13) (2026-12-06)


### Bug Fixes

* Nothing changed, triggered by a Rust version release ([#5267](https://github.com/taskforcesh/bullmq/issues/5267)) ([ad55224](https://github.com/taskforcesh/bullmq/commit/ad5522439afcad33c901ac4ab2401ee61a8f7b62))

## [6.7.12](https://github.com/taskforcesh/bullmq/compare/v6.7.11...v6.7.12) (2026-12-03)


### Bug Fixes

* **deps:** update security patches [security] ([#5200](https://github.com/taskforcesh/bullmq/issues/5200)) ([9640692](https://github.com/taskforcesh/bullmq/commit/9640692f4ac5ed805a6a31f297c19ac524ecdb1b))

## [6.7.11](https://github.com/taskforcesh/bullmq/compare/v6.7.10...v6.7.11) (2026-12-02)


### Bug Fixes

* Nothing changed, triggered by a Rust version release ([#5228](https://github.com/taskforcesh/bullmq/issues/5228)) ([808ab3b](https://github.com/taskforcesh/bullmq/commit/808ab3b3fcac3809e9c1b4dc8c856d2d4c0da55b))

## [6.7.10](https://github.com/taskforcesh/bullmq/compare/v6.7.9...v6.7.10) (2026-11-24)


### Bug Fixes

* **deps:** resolve minimatch vulnerability ([#5177](https://github.com/taskforcesh/bullmq/issues/5177)) ([7479e8d](https://github.com/taskforcesh/bullmq/commit/7479e8d73e1740dccd2d0da8053a44b0fb7ada9b))

## [6.7.9](https://github.com/taskforcesh/bullmq/compare/v6.7.8...v6.7.9) (2026-11-24)


### Bug Fixes

* **postgres:** validate the lock token in move_active_to_wait (python) (elixir) (dotnet) ([#5215](https://github.com/taskforcesh/bullmq/issues/5215)) ([c105166](https://github.com/taskforcesh/bullmq/commit/c105166858ca2244d18130229befb920d1704927))

## [6.7.8](https://github.com/taskforcesh/bullmq/compare/v6.7.7...v6.7.8) (2026-11-19)


### Bug Fixes

* **deps:** update dependency cron-parser to v5.10.6 [security] ([#5150](https://github.com/taskforcesh/bullmq/issues/5150)) ([db233ed](https://github.com/taskforcesh/bullmq/commit/db233ed33c592d660d985f6a0fbb767a95d88a13))
* **postgres:** don't report a claimable job while the queue is maxed (python)(elixir)(dotnet) ([#5163](https://github.com/taskforcesh/bullmq/issues/5163)) ([42745d5](https://github.com/taskforcesh/bullmq/commit/42745d5e29fae50bf5f255bf2285cde903c2497a))

## [6.7.7](https://github.com/taskforcesh/bullmq/compare/v6.7.6...v6.7.7) (2026-11-17)


### Bug Fixes

* **deps:** update dependency cron-parser to v5.10.5 [security] ([#5137](https://github.com/taskforcesh/bullmq/issues/5137)) ([2c0cb51](https://github.com/taskforcesh/bullmq/commit/2c0cb519d5a4cd631574dc07dffce3807a3c38c4))

## [6.7.6](https://github.com/taskforcesh/bullmq/compare/v6.7.5...v6.7.6) (2026-11-12)


### Bug Fixes

* **flow:** remove deduplication key that is associated with parent job that is removed (python) (elixir) (php) (rust) (dotnet) ([#5078](https://github.com/taskforcesh/bullmq/issues/5078)) ([2353552](https://github.com/taskforcesh/bullmq/commit/2353552f1e9f55db2bdfa5bdcf604e2cead7972a))

## [6.7.5](https://github.com/taskforcesh/bullmq/compare/v6.7.4...v6.7.5) (2026-11-11)


### Bug Fixes

* **schedulers:** remove unused count option property that must be internal ([#5109](https://github.com/taskforcesh/bullmq/issues/5109)) ([09b4832](https://github.com/taskforcesh/bullmq/commit/09b48329afc70adac2cf437adaf1c448ad5538ef))
* **telemetry:** record original job errors on the processing span ([#4915](https://github.com/taskforcesh/bullmq/issues/4915)) ([cf91c88](https://github.com/taskforcesh/bullmq/commit/cf91c887f6a0a7d383c74345f78127764161157a))

## [6.7.4](https://github.com/taskforcesh/bullmq/compare/v6.7.3...v6.7.4) (2026-11-11)


### Bug Fixes

* **postgres:** count waiting jobs while the queue is paused ([#5095](https://github.com/taskforcesh/bullmq/issues/5095)) fixes [#5083](https://github.com/taskforcesh/bullmq/issues/5083) ([5228077](https://github.com/taskforcesh/bullmq/commit/52280774cf3413d10a8c970fd7dc93be6a509fea))

## [6.7.3](https://github.com/taskforcesh/bullmq/compare/v6.7.2...v6.7.3) (2026-11-10)


### Bug Fixes

* **deps:** update dependency cron-parser to v5.10.4 ([#5098](https://github.com/taskforcesh/bullmq/issues/5098)) ([6b7fd10](https://github.com/taskforcesh/bullmq/commit/6b7fd10ce096d7b7b402c6996ff832df1ce38a96))

## [6.7.2](https://github.com/taskforcesh/bullmq/compare/v6.7.1...v6.7.2) (2026-11-07)


### Bug Fixes

* **deps:** pin dependencies [security] ([#5002](https://github.com/taskforcesh/bullmq/issues/5002)) ([fe30cde](https://github.com/taskforcesh/bullmq/commit/fe30cde1f1f586e6824c523760cf9aa608f4f822))

## [6.7.1](https://github.com/taskforcesh/bullmq/compare/v6.7.0...v6.7.1) (2026-11-06)


### Bug Fixes

* **deps:** update dependency semver to v7.8.6 ([#5077](https://github.com/taskforcesh/bullmq/issues/5077)) ([85194b6](https://github.com/taskforcesh/bullmq/commit/85194b6b8549b222e23cea6f4adc29c918565c6a))

# [6.7.0](https://github.com/taskforcesh/bullmq/compare/v6.6.1...v6.7.0) (2026-11-04)


### Features

* **queue:** count delayed jobs before a timestamp ([#5026](https://github.com/taskforcesh/bullmq/issues/5026)) ([304edc3](https://github.com/taskforcesh/bullmq/commit/304edc32066f13f4bd943ce83299b09d7e202ae8))

## [6.6.1](https://github.com/taskforcesh/bullmq/compare/v6.6.0...v6.6.1) (2026-11-04)


### Bug Fixes

* **deps:** update dependency cron-parser to v5.10.3 [security] ([#5061](https://github.com/taskforcesh/bullmq/issues/5061)) ([5152f03](https://github.com/taskforcesh/bullmq/commit/5152f03f80a993b1e5eaf0704e286376bcf0abcb))
* **sandbox:** let worker threads finish their current job on close(true) ([#4991](https://github.com/taskforcesh/bullmq/issues/4991)) ([467afe5](https://github.com/taskforcesh/bullmq/commit/467afe555e3b9ff8c3a504a7da1ffee001edbde5))

# [6.6.0](https://github.com/taskforcesh/bullmq/compare/v6.5.4...v6.6.0) (2026-11-04)


### Features

* **deduplication:** support schedule option (python) (elixir) (php) (rust) (dotnet) ([#5048](https://github.com/taskforcesh/bullmq/issues/5048)) ([31b151d](https://github.com/taskforcesh/bullmq/commit/31b151d3236183e3707f178a1b4c79b83f607bdf))

## [6.5.4](https://github.com/taskforcesh/bullmq/compare/v6.5.3...v6.5.4) (2026-11-02)


### Bug Fixes

* **deps:** update dependency msgpackr to v2.1.3 [security] ([#5051](https://github.com/taskforcesh/bullmq/issues/5051)) ([fce8223](https://github.com/taskforcesh/bullmq/commit/fce82231be63f2d31d9e98425fd13884f365f3ec))

## [6.5.3](https://github.com/taskforcesh/bullmq/compare/v6.5.2...v6.5.3) (2026-10-31)


### Bug Fixes

* **node-redis:** clear ended status when connect() reopens the client ([#4952](https://github.com/taskforcesh/bullmq/issues/4952)) ([0928d9f](https://github.com/taskforcesh/bullmq/commit/0928d9f53bf8c11b66c156d1a56822f5a9a8acd7))

## [6.5.2](https://github.com/taskforcesh/bullmq/compare/v6.5.1...v6.5.2) (2026-10-30)


### Bug Fixes

* **relay:** format exclusive time bounds without precision loss ([#5043](https://github.com/taskforcesh/bullmq/issues/5043)) ([19ae429](https://github.com/taskforcesh/bullmq/commit/19ae4294dc0fd0dfb59bd61a9a62d525d6589b72))

## [6.5.1](https://github.com/taskforcesh/bullmq/compare/v6.5.0...v6.5.1) (2026-10-28)


### Bug Fixes

* **flow:** defer parent release until all children are added (python) (elixir) (rust) (dotnet) ([#4988](https://github.com/taskforcesh/bullmq/issues/4988)) fixes [#4944](https://github.com/taskforcesh/bullmq/issues/4944) ([0e1a990](https://github.com/taskforcesh/bullmq/commit/0e1a990ebcb704c3a8e1b9dae564665ba6487219))

# [6.5.0](https://github.com/taskforcesh/bullmq/compare/v6.4.2...v6.5.0) (2026-10-26)


### Features

* enforce node: protocol for built-in module imports ([#5016](https://github.com/taskforcesh/bullmq/issues/5016)) ([52255a9](https://github.com/taskforcesh/bullmq/commit/52255a96309e28e4b8c6247d3249981408596197))

## [6.4.2](https://github.com/taskforcesh/bullmq/compare/v6.4.1...v6.4.2) (2026-10-24)


### Bug Fixes

* **deps:** pin fast-uri to patched version ([#5009](https://github.com/taskforcesh/bullmq/issues/5009)) ([f42514c](https://github.com/taskforcesh/bullmq/commit/f42514c3d716dc81c2bbc65b883c9dc545fcb56d))

## [6.4.1](https://github.com/taskforcesh/bullmq/compare/v6.4.0...v6.4.1) (2026-10-23)


### Bug Fixes

* **deps:** update security patches [security] ([#4986](https://github.com/taskforcesh/bullmq/issues/4986)) ([5289377](https://github.com/taskforcesh/bullmq/commit/528937798456bd60ef7d2d5d6df536862e004e87))

# [6.4.0](https://github.com/taskforcesh/bullmq/compare/v6.3.19...v6.4.0) (2026-10-21)


### Features

* add support for reliable realtime messaging ([#4904](https://github.com/taskforcesh/bullmq/issues/4904)) ([253bc4b](https://github.com/taskforcesh/bullmq/commit/253bc4b1acd9c6030c01817b38ae65e067666ed4))

## [6.3.19](https://github.com/taskforcesh/bullmq/compare/v6.3.18...v6.3.19) (2026-10-20)


### Performance Improvements

* **deduplication:** use LPOS for keepLastIfActive membership check (python)(elixir)(php)(rust) ([#4956](https://github.com/taskforcesh/bullmq/issues/4956)) ([8796b66](https://github.com/taskforcesh/bullmq/commit/8796b66653baa58b8ecf261d7d7595cc8b72e020)), closes [#4613](https://github.com/taskforcesh/bullmq/issues/4613)

## [6.3.18](https://github.com/taskforcesh/bullmq/compare/v6.3.17...v6.3.18) (2026-10-20)


### Bug Fixes

* **job:** preserve last error when maxStartedAttempts is reached ([#4969](https://github.com/taskforcesh/bullmq/issues/4969)) ([5a04c20](https://github.com/taskforcesh/bullmq/commit/5a04c20b4c7fb6f13bccac1954bf4bdef2be8d80))

## [6.3.17](https://github.com/taskforcesh/bullmq/compare/v6.3.16...v6.3.17) (2026-10-18)


### Bug Fixes

* **worker:** wake up the main loop when resuming after pause(true) ([#4949](https://github.com/taskforcesh/bullmq/issues/4949)) fixes [#4947](https://github.com/taskforcesh/bullmq/issues/4947) ([a5e710b](https://github.com/taskforcesh/bullmq/commit/a5e710bf4d1bf689fe40a372b3f0ddbbaaab33cc))

## [6.3.16](https://github.com/taskforcesh/bullmq/compare/v6.3.15...v6.3.16) (2026-10-17)


### Bug Fixes

* **valkey-glide:** route INFO to a single node in cluster mode ([#4891](https://github.com/taskforcesh/bullmq/issues/4891)) ([d47e42b](https://github.com/taskforcesh/bullmq/commit/d47e42bd2a9da0c301a02dbd60057eb7a1eb9b75))

## [6.3.15](https://github.com/taskforcesh/bullmq/compare/v6.3.14...v6.3.15) (2026-10-14)


### Bug Fixes

* **job:** respect priority when retrying a finished job (python) (elixir) (rust) (dotnet) ([#4926](https://github.com/taskforcesh/bullmq/issues/4926)) ([afc9711](https://github.com/taskforcesh/bullmq/commit/afc9711a89fe9e38547f09a79bce4566049266c0))

## [6.3.14](https://github.com/taskforcesh/bullmq/compare/v6.3.13...v6.3.14) (2026-10-13)


### Bug Fixes

* **deps:** upgrade cron-parser to v5.10.2 [security] ([#4896](https://github.com/taskforcesh/bullmq/issues/4896)) ([f838e24](https://github.com/taskforcesh/bullmq/commit/f838e24cd88443337c8adb28b976963da87c6476))

## [6.3.13](https://github.com/taskforcesh/bullmq/compare/v6.3.12...v6.3.13) (2026-10-12)


### Bug Fixes

* **queue:** move children retried by retryJobs back to their parent's dependencies ([#4879](https://github.com/taskforcesh/bullmq/issues/4879)) (python)(elixir)(php)(rust)(dotnet) ([3d82850](https://github.com/taskforcesh/bullmq/commit/3d828501874eede00b997902068d301803b64c0f)), closes [#4236](https://github.com/taskforcesh/bullmq/issues/4236)

## [6.3.12](https://github.com/taskforcesh/bullmq/compare/v6.3.11...v6.3.12) (2026-10-09)


### Bug Fixes

* **postgres:** inline SQL at build time to restore single-file bundler support ([#4822](https://github.com/taskforcesh/bullmq/issues/4822)) ([c6bc9a4](https://github.com/taskforcesh/bullmq/commit/c6bc9a4c869b3ea0d02ba4475b11de614bf3ecd7)), closes [#4603](https://github.com/taskforcesh/bullmq/issues/4603)

## [6.3.11](https://github.com/taskforcesh/bullmq/compare/v6.3.10...v6.3.11) (2026-10-01)


### Bug Fixes

* **worker:** detach stalled checker from telemetry context to prevent trace leak ([#4812](https://github.com/taskforcesh/bullmq/issues/4812)) fixes [#4731](https://github.com/taskforcesh/bullmq/issues/4731) ([01b8b14](https://github.com/taskforcesh/bullmq/commit/01b8b14a973984845dc0bbcefccf35b3ed30782d))

## [6.3.10](https://github.com/taskforcesh/bullmq/compare/v6.3.9...v6.3.10) (2026-09-29)


### Bug Fixes

* **worker:** stop infinite connection-error retries during shutdown ([#4833](https://github.com/taskforcesh/bullmq/issues/4833)) ([96e0a96](https://github.com/taskforcesh/bullmq/commit/96e0a96b9f0be7d16eba9c2b6823ba9488101121))

## [6.3.9](https://github.com/taskforcesh/bullmq/compare/v6.3.8...v6.3.9) (2026-09-25)


### Bug Fixes

* **connection:** infer backend-specific connection options instead of hiding mismatches with casts ([#4796](https://github.com/taskforcesh/bullmq/issues/4796)) ([10dc93c](https://github.com/taskforcesh/bullmq/commit/10dc93c59790cfffb117624311ca3983172955a8))

## [6.3.8](https://github.com/taskforcesh/bullmq/compare/v6.3.7...v6.3.8) (2026-09-18)


### Bug Fixes

* **postgres:** retry the LISTEN connection after a failed connect ([#4781](https://github.com/taskforcesh/bullmq/issues/4781)) ([48a550b](https://github.com/taskforcesh/bullmq/commit/48a550b39ce29f69e398dde6e3ce3c62c873b723)), closes [#4729](https://github.com/taskforcesh/bullmq/issues/4729)

## [6.3.7](https://github.com/taskforcesh/bullmq/compare/v6.3.6...v6.3.7) (2026-09-18)


### Bug Fixes

* **deduplication:** remove deduplication key if job key does not longer exist (python) (elixir) (php) (rust) (dotnet) ([#4768](https://github.com/taskforcesh/bullmq/issues/4768)) ([75bb3a0](https://github.com/taskforcesh/bullmq/commit/75bb3a059ff214b419553822d41d3e8eaff7e888))

## [6.3.6](https://github.com/taskforcesh/bullmq/compare/v6.3.5...v6.3.6) (2026-09-14)


### Bug Fixes

* **bun:** allow nested duplicate() on lazy Bun adapter ([#4723](https://github.com/taskforcesh/bullmq/issues/4723)) ([438a1d8](https://github.com/taskforcesh/bullmq/commit/438a1d83ef3b6c2c28d1901c038223f1ab7a0a27))

## [6.3.5](https://github.com/taskforcesh/bullmq/compare/v6.3.4...v6.3.5) (2026-09-14)


### Bug Fixes

* **deps:** update dependency cron-parser to v5.10.1 ([#4738](https://github.com/taskforcesh/bullmq/issues/4738)) ([d4b0414](https://github.com/taskforcesh/bullmq/commit/d4b041487fef73c7b6f611b8c401646bfb0fe3a7))

## [6.3.4](https://github.com/taskforcesh/bullmq/compare/v6.3.3...v6.3.4) (2026-09-01)


### Bug Fixes

* Nothing changed, triggered by a Rust version release

## [6.3.3](https://github.com/taskforcesh/bullmq/compare/v6.3.2...v6.3.3) (2026-08-31)


### Bug Fixes

* **bun:** duplicate() and reconnect target the correct server ([#4591](https://github.com/taskforcesh/bullmq/issues/4591)) ([e9b5679](https://github.com/taskforcesh/bullmq/commit/e9b5679864e428c9791ed18901d3dc50bf401e84))
* **worker:** keep blocking client alive when parked in reconnecting ([#4586](https://github.com/taskforcesh/bullmq/issues/4586)) ([8fd4850](https://github.com/taskforcesh/bullmq/commit/8fd48506030d83841a0cacf993ff85c7e56ab7de))

## [6.3.2](https://github.com/taskforcesh/bullmq/compare/v6.3.1...v6.3.2) (2026-08-29)


### Bug Fixes

* **deps:** upgrade msgpackr to 2.1.0 and uuid to 1.26.0 (rust) ([#4621](https://github.com/taskforcesh/bullmq/issues/4621)) ([74987e9](https://github.com/taskforcesh/bullmq/commit/74987e914f22e7647662406861e2ad3101b883d4))
* **worker:** delegate maximumBlockTimeout to the backend (python) ([#4644](https://github.com/taskforcesh/bullmq/issues/4644)) ([ea4543c](https://github.com/taskforcesh/bullmq/commit/ea4543cc78aa11935ed5e9af7d4b47fd3e23aea0))

## [6.3.1](https://github.com/taskforcesh/bullmq/compare/v6.3.0...v6.3.1) (2026-08-27)


### Bug Fixes

* Nothing changed, triggered by a elixir version release

# [6.3.0](https://github.com/taskforcesh/bullmq/compare/v6.2.2...v6.3.0) (2026-08-26)


### Features

* **postgres:** forward :ssl option to Postgrex connection ([#4631](https://github.com/taskforcesh/bullmq/issues/4631)) (elixir) ([bb569b8](https://github.com/taskforcesh/bullmq/commit/bb569b824154028c4d76aba86c0cfb0986928f3d))

## [6.2.2](https://github.com/taskforcesh/bullmq/compare/v6.2.1...v6.2.2) (2026-08-25)


### Performance Improvements

* **queue:** do not affect rate limit when processing deferred failures (python) (elixir) (rust) (dotnet) ([#4607](https://github.com/taskforcesh/bullmq/issues/4607)) ([ec4be04](https://github.com/taskforcesh/bullmq/commit/ec4be04c04725f5e341920ddef98adf7874a41d5))

## [6.2.1](https://github.com/taskforcesh/bullmq/compare/v6.2.0...v6.2.1) (2026-08-25)


### Bug Fixes

* Nothing changed, triggered by a elixir version release

# [6.2.0](https://github.com/taskforcesh/bullmq/compare/v6.1.2...v6.2.0) (2026-08-21)


### Features

* **types:** add generic ProgressType parameter to Job and Worker ([#4529](https://github.com/taskforcesh/bullmq/issues/4529)) fixes [#3721](https://github.com/taskforcesh/bullmq/issues/3721) ([c06b51c](https://github.com/taskforcesh/bullmq/commit/c06b51cd3aacd0d9ee65e2544220c89f24d2479c))

## [6.1.2](https://github.com/taskforcesh/bullmq/compare/v6.1.1...v6.1.2) (2026-08-16)


### Bug Fixes

* **deps:** update security patches [security] ([#4566](https://github.com/taskforcesh/bullmq/issues/4566)) ([cb37233](https://github.com/taskforcesh/bullmq/commit/cb372332210af739efb159b6ac2ffc3fdd4d4d2d))

## [6.1.1](https://github.com/taskforcesh/bullmq/compare/v6.1.0...v6.1.1) (2026-08-14)


### Bug Fixes

* **flow:** allow parent opts from root parent ([#4548](https://github.com/taskforcesh/bullmq/issues/4548)) fixes [#4547](https://github.com/taskforcesh/bullmq/issues/4547) ([ab7009d](https://github.com/taskforcesh/bullmq/commit/ab7009da8a732d8d5e8f13228e1ef81806422128))

# [6.1.0](https://github.com/taskforcesh/bullmq/compare/v6.0.11...v6.1.0) (2026-08-12)


### Features

* **postgres:** make schema migrations explicit ([#4544](https://github.com/taskforcesh/bullmq/issues/4544)) ([ee714dc](https://github.com/taskforcesh/bullmq/commit/ee714dc803a43761eba921df3af5c8da0c2258cf))

## [6.0.11](https://github.com/taskforcesh/bullmq/compare/v6.0.10...v6.0.11) (2026-08-10)


### Bug Fixes

* **deps:** update security patches [security] ([#4539](https://github.com/taskforcesh/bullmq/issues/4539)) ([48c5426](https://github.com/taskforcesh/bullmq/commit/48c54268642b724b8823086db2c6d1a61c10c3cf))

## [6.0.10](https://github.com/taskforcesh/bullmq/compare/v6.0.9...v6.0.10) (2026-08-10)


### Bug Fixes

* make ioredis optional ([#4513](https://github.com/taskforcesh/bullmq/issues/4513)) ([30c2c75](https://github.com/taskforcesh/bullmq/commit/30c2c7518a8a754d6f688de3373df8113f4df7b1))

## [6.0.9](https://github.com/taskforcesh/bullmq/compare/v6.0.8...v6.0.9) (2026-08-07)


### Bug Fixes

* **events:** type completed event returnvalue as deserialized value ([#4441](https://github.com/taskforcesh/bullmq/issues/4441)) fixes [#4147](https://github.com/taskforcesh/bullmq/issues/4147) ([5910ccc](https://github.com/taskforcesh/bullmq/commit/5910cccfc8a773067621953087d0d055670e1e2a))

## [6.0.8](https://github.com/taskforcesh/bullmq/compare/v6.0.7...v6.0.8) (2026-08-05)


### Bug Fixes

* **deps:** avoid deep ioredis import so postgres backend works without ioredis internals ([#4437](https://github.com/taskforcesh/bullmq/issues/4437)) fixes [#4435](https://github.com/taskforcesh/bullmq/issues/4435) ([550e446](https://github.com/taskforcesh/bullmq/commit/550e446db235be4bb9ee15d4d882632e139b3afb))
* **postgres:** fail fast when SQL loader directory cannot be resolved ([#4482](https://github.com/taskforcesh/bullmq/issues/4482)) ([f3936a2](https://github.com/taskforcesh/bullmq/commit/f3936a22fe564ddf3468ee8388e7024ad9a76265))

## [6.0.7](https://github.com/taskforcesh/bullmq/compare/v6.0.6...v6.0.7) (2026-08-04)


### Bug Fixes

* **worker:** recover blocking reads that never settle after a reconnect fixes [#4479](https://github.com/taskforcesh/bullmq/issues/4479) ([#4484](https://github.com/taskforcesh/bullmq/issues/4484)) ([e7e9a64](https://github.com/taskforcesh/bullmq/commit/e7e9a6478d39d43406559b03410b2c5c28639e74))

## [6.0.6](https://github.com/taskforcesh/bullmq/compare/v6.0.5...v6.0.6) (2026-08-03)


### Bug Fixes

* **deps:** update cron-parser to v5.7.0 ([#4462](https://github.com/taskforcesh/bullmq/issues/4462)) ([a514f2d](https://github.com/taskforcesh/bullmq/commit/a514f2d3976848aa631de22bfa458b7e9f60b384))

## [6.0.5](https://github.com/taskforcesh/bullmq/compare/v6.0.4...v6.0.5) (2026-08-01)


### Bug Fixes

* No Node.js changes.

## [6.0.4](https://github.com/taskforcesh/bullmq/compare/v6.0.3...v6.0.4) (2026-08-01)


### Bug Fixes

* **deps:** update security patches [security] ([#4444](https://github.com/taskforcesh/bullmq/issues/4444)) ([c1cf328](https://github.com/taskforcesh/bullmq/commit/c1cf32881474f3f1e9b620e025abde07a359eb06))

## [6.0.3](https://github.com/taskforcesh/bullmq/compare/v6.0.2...v6.0.3) (2026-07-31)


### Bug Fixes

* **postgres:** drop redundant bullmq_ prefix from schema objects ([#4436](https://github.com/taskforcesh/bullmq/issues/4436)) (elixir) (python) ([067a73f](https://github.com/taskforcesh/bullmq/commit/067a73f3666a493c36c03ec2cca8228ae149f043))

## [6.0.2](https://github.com/taskforcesh/bullmq/compare/v6.0.1...v6.0.2) (2026-07-31)


### Bug Fixes

* No Node.js changes.

## [6.0.1](https://github.com/taskforcesh/bullmq/compare/v6.0.0...v6.0.1) (2026-07-31)


### Bug Fixes

* No Node.js changes.

# [6.0.0](https://github.com/taskforcesh/bullmq/compare/v5.81.3...v6.0.0) (2026-07-30)


### Features

* release BullMQ v6 with pluggable queue backends (php) (python) (elixir) ([e1f86ef](https://github.com/taskforcesh/bullmq/commit/e1f86effc5bddda5b70d890866d9a490555e41ff))
* Introduce the IQueueBackend abstraction, Redis and PostgreSQL backends, and the accompanying v6 updates across the supported language clients.

### BREAKING CHANGES

* High-level classes no longer expose Redis internals. The optional Connection constructor parameter is replaced by an optional BackendFactory. Queue#client, Queue#redisVersion, Queue#databaseType, Worker#blockingClient, and FlowProducer#client are removed. Access the raw Redis client through the RedisQueueBackend returned by getBackend(). Worker#waitUntilReady() now resolves to void instead of the Redis client.
* Legacy repeatable jobs and their APIs are removed. This includes the repeat option on Queue#add and Queue#addBulk, the Repeat class, Queue#getRepeatableJobs(), Queue#removeRepeatable(), and Queue#removeRepeatableByKey(). Migrate recurring jobs to Job Schedulers.
* The minimum supported Node.js version is now 14.17.0.
* Worker#resume() is now asynchronous, returns `Promise<void>`, and must be awaited.
* Queue#clean() telemetry now reports the number of cleaned jobs instead of recording the complete array of job IDs.
* The deprecated TelemetryAttributes JobFinishedTimestamp and TelemetryAttributes.JobStatus members are removed. Telemetry uses JobState, and workers no longer set JobFinishedTimestamp on spans.
* Meter#createGauge() is now required for telemetry adapters.
* The deprecated debounce option and Job#debounceId property are removed. Use deduplication and Job#deduplicationId instead.
* The deprecated debounced event is removed. Listen for the deduplicated event instead.
* FlowJob now distinguishes parent and leaf nodes. Deduplication is no longer allowed on parent flow nodes.
* Job#discard() is removed from the Node.js API. Use UnrecoverableError instead.
* The legacy nextSchedulerJobId property is removed from Job and JobJson.
* ioredis is no longer installed as a direct dependency and is now an optional peer dependency. Redis users must install ioredis explicitly.
* The paused job state is removed from JobType and from the default Queue#getJobCounts() result. Jobs in a paused queue are represented as waiting.
* RepeatOptions no longer accepts the cron-parser currentDate, utc, or nthDayOfWeek options. Use tz: 'UTC' instead of utc: true.
* The public Redis implementation exports Scripts, createScripts, JobJsonRaw, and RedisJobOptions are removed. Use the backend APIs instead.
