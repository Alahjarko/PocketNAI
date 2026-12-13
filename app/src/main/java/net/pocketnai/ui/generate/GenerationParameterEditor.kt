package net.pocketnai.ui.generate

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import net.pocketnai.domain.image.PixelSize
import net.pocketnai.domain.image.ResolutionPlanner
import net.pocketnai.domain.model.*
import net.pocketnai.ui.generate.GenerateViewModel.UiState

internal class GenerationParameterEditor(
    private val state: MutableStateFlow<UiState>,
    private val enforceNormal: (UiState) -> Boolean,
    private val opusMinimumConflict: (UiState) -> UiState,
    private val applyOpusV5Preset: (UiState) -> UiState,
) {
    fun addCharacter(character: CharacterPrompt = CharacterPrompt()) {
        state.update { current ->
            if (current.params.characters.size >= CharacterPrompt.limitFor(current.params.model)) return@update current
            current.copy(params = current.params.copy(characters = current.params.characters + character))
        }
    }

    fun removeCharacter(index: Int) {
        state.update { current ->
            val list = current.params.characters.toMutableList()
            if (index in list.indices) {
                val removed = list.removeAt(index)
                current.copy(
                    params = current.params.copy(characters = list),
                    directorReferences = current.directorReferences.filterNot { it.ownerCharacterId == removed.id }
                        .mapIndexed { ordinal, ref -> ref.copy(ordinal = ordinal) },
                )
            } else current
        }
    }

    fun updateCharacter(index: Int, character: CharacterPrompt) {
        state.update { current ->
            val list = current.params.characters.toMutableList()
            if (index in list.indices) {
                val moved = list[index].centerX != character.centerX || list[index].centerY != character.centerY
                list[index] = character
                current.copy(params = current.profile.normalize(current.params.copy(characters = list,
                    useCharacterCoordinates = current.params.useCharacterCoordinates || moved)))
            } else current
        }
    }

    fun onCharacterCoordinateModeChange(enabled: Boolean) {
        state.update { it.copy(params = it.profile.normalize(it.params.copy(useCharacterCoordinates = enabled))) }
    }

    /**
     * 切换模型。
     *
     * 规划书 8.4 的要求是“不静默替换后立即生成”，因此这里的处理是：
     * 保留仍然合法的参数，只把目标模型不支持的采样器/调度组合换回目标模型默认值，
     * 并把这次替换明确告知用户。
     */
    fun onModelSelected(model: ImageModel) {
        state.update { current ->
            if (current.params.model == model) return@update current
            val target = ModelCatalog.profileOf(model)
            val migrated = GenerationParams.migrateTo(target, current.params)
            val notice = when {
                migrated.sampler != current.params.sampler ->
                    "已切换到 ${target.displayName}：原采样器不适用，已改用 ${target.defaultSampler.displayName}"

                migrated.noiseSchedule != current.params.noiseSchedule ->
                    "已切换到 ${target.displayName}：原 Noise Schedule 不适用，已改用 ${target.defaultNoiseSchedule.displayName}"

                migrated.size != current.params.size ->
                    "已切换到 ${target.displayName}：原尺寸不适用，已改用 ${target.defaultSize.label}"

                else -> null
            }
            applyOpusV5Preset(current.copy(params = target.normalize(migrated), modelSwitchNotice = notice,
                error = null, referenceError = null))
        }
    }

    /** 切换 Resolution 档位；优先保持方向，无该方向时使用档位首项。 */
    fun onResolutionTierChange(tier: ResolutionTier) {
        state.update { current ->
            val next = current.profile.sizeInTier(tier, current.params.size)
                ?: return@update current
            // 选档位即退出自定义模式：同一时刻只能有一套尺寸是"生效的"。
            val candidate = current.copy(
                params = current.params.copy(size = next, outputSize = null),
                customResolution = null,
                customResolutionError = null,
            )
            if (candidate.params.isMediumEffort && enforceNormal(candidate))
                opusMinimumConflict(current) else applyOpusV5Preset(candidate)
        }
    }

    /** 切换横竖方方向，保持当前档位不变。 */
    fun onOrientationChange(orientation: ImageOrientation) {
        state.update { current ->
            val tier = current.profile.tierOf(current.params.size) ?: ResolutionTier.NORMAL
            val next = current.profile.sizeFor(tier, orientation) ?: return@update current
            val candidate = current.copy(
                params = current.params.copy(size = next, outputSize = null),
                customResolution = null,
                customResolutionError = null,
            )
            if (candidate.params.isMediumEffort && enforceNormal(candidate))
                opusMinimumConflict(current) else applyOpusV5Preset(candidate)
        }
    }

    /**
     * 进入自定义分辨率模式。
     *
     * 输入框用当前生效的**最终尺寸**做初值（而不是画布尺寸）：用户刚在预设里选了
     * 1216×832，切到自定义时看到的应该是 1216×832，而不是被对齐过的别的值。
     */
    fun onCustomResolutionEnabled() {
        state.update { current ->
            val target = current.params.targetSize
            applyCustomResolution(
                current.copy(
                    customResolution = CustomResolution(
                        width = target.width,
                        height = target.height,
                        // 已经处于裁切状态时保持"精确"勾选，避免切一下模式就丢了意图。
                        exactOutput = current.params.needsCrop,
                    ),
                    customResolutionError = null,
                ),
            )
        }
    }

    /** 退出自定义模式，回到面积最接近的预设。 */
    fun onCustomResolutionDisabled() {
        state.update { current ->
            val profile = current.profile
            val area = current.params.targetSize.totalPixels
            val nearest = profile.sizeOptions
                .minByOrNull { kotlin.math.abs(it.size.totalPixels - area) }
                ?.size
                ?: profile.defaultSize
            val candidate = current.copy(
                customResolution = null,
                customResolutionError = null,
                params = current.params.copy(size = nearest, outputSize = null),
            )
            if (candidate.params.isMediumEffort && enforceNormal(candidate))
                opusMinimumConflict(current) else applyOpusV5Preset(candidate)
        }
    }

    fun onCustomWidthChange(width: Int) {
        state.update { current ->
            val custom = current.customResolution ?: return@update current
            applyCustomResolution(current.copy(customResolution = custom.copy(width = width)))
        }
    }

    fun onCustomHeightChange(height: Int) {
        state.update { current ->
            val custom = current.customResolution ?: return@update current
            applyCustomResolution(current.copy(customResolution = custom.copy(height = height)))
        }
    }

    /** 交换宽高：竖屏 ↔ 横屏。 */
    fun onCustomSwapDimensions() {
        state.update { current ->
            val custom = current.customResolution ?: return@update current
            applyCustomResolution(
                current.copy(
                    customResolution = custom.copy(width = custom.height, height = custom.width),
                ),
            )
        }
    }

    /** 切换"精确最终尺寸"。 */
    fun onCustomExactOutputChange(exactOutput: Boolean) {
        state.update { current ->
            val custom = current.customResolution ?: return@update current
            applyCustomResolution(
                current.copy(customResolution = custom.copy(exactOutput = exactOutput)),
            )
        }
    }

    /**
     * 把自定义目标尺寸换算成画布尺寸与最终尺寸，写进 `params`。
     *
     * **唯一的写入点**：`params.size` 永远是 64 对齐的合法画布（请求与计费都用它），
     * `params.outputSize` 只在需要裁切时才有值。算不出来时**保留上一次的合法尺寸**
     * 并把原因记下来显示 —— 输入框被清空或敲成 12 时不该发非法请求，
     * 也不该把用户正在输入的数值重置掉。
     */
    private fun applyCustomResolution(current: UiState): UiState {
        val custom = current.customResolution ?: return current
        return when (
            val result = ResolutionPlanner.plan(
                PixelSize(custom.width, custom.height),
                exactOutput = custom.exactOutput,
            )
        ) {
            is ResolutionPlanner.Result.Success -> {
                val plan = result.plan
                current.copy(
                    params = current.params.copy(
                        size = ImageSizePreset(plan.generationSize.width, plan.generationSize.height),
                        outputSize = if (plan.needsCrop) {
                            ImageSizePreset(plan.targetSize.width, plan.targetSize.height)
                        } else {
                            null
                        },
                    ),
                    customResolutionError = null,
                )
            }

            is ResolutionPlanner.Result.Failure -> current.copy(customResolutionError = result.reason)
        }
    }

    fun onSampleCountChange(count: Int) {
        state.update { current ->
            val max = current.profile.maxSampleCount
            current.copy(params = current.params.copy(sampleCount = count.coerceIn(1, max)))
        }
    }

    fun onStepsChange(steps: Int) {
        state.update { current ->
            if (current.params.isMediumEffort) current
            else applyOpusV5Preset(current.copy(params = current.params.copy(steps = steps.coerceIn(1, 50))))
        }
    }

    fun onGuidanceChange(guidance: Double) {
        state.update { current ->
            current.copy(
                params = current.params.copy(guidance = current.profile.guidanceRange.clamp(guidance)),
            )
        }
    }

    fun onCfgRescaleChange(value: Double) {
        state.update { current ->
            current.copy(
                params = current.params.copy(
                    cfgRescale = current.profile.cfgRescaleRange.clamp(value),
                ),
            )
        }
    }

    /** 采样器变化时必须同时收敛 Noise Schedule，避免留下无效组合（规划书 3.1）。 */
    fun onSamplerSelected(sampler: Sampler) {
        state.update { current ->
            val schedules = current.profile.availableSchedulesFor(sampler)
            if (schedules.isEmpty()) return@update current
            val schedule = when {
                current.params.noiseSchedule in schedules -> current.params.noiseSchedule
                else -> current.profile.defaultScheduleFor(sampler) ?: schedules.first()
            }
            current.copy(params = current.params.copy(sampler = sampler, noiseSchedule = schedule))
        }
    }

    fun onNoiseScheduleSelected(schedule: NoiseSchedule) {
        state.update { current ->
            if (schedule !in current.profile.availableSchedulesFor(current.params.sampler)) {
                return@update current
            }
            current.copy(params = current.params.copy(noiseSchedule = schedule))
        }
    }

    fun onSeedModeChange(mode: SeedMode) {
        state.update { it.copy(params = it.params.copy(seedMode = mode)) }
    }

    fun onSeedChange(value: String) {
        // 只接受数字，空串按 0 处理；超出 uint32 时夹取，不静默丢弃用户输入。
        val parsed = value.filter { it.isDigit() }.take(10).toLongOrNull() ?: 0L
        state.update {
            it.copy(
                params = it.params.copy(
                    baseSeed = parsed.coerceIn(0L, GenerationParams.MAX_SEED),
                ),
            )
        }
    }

    fun onRandomizeSeed() {
        state.update {
            it.copy(params = it.params.copy(baseSeed = kotlin.random.Random.nextLong(0L, GenerationParams.MAX_SEED + 1)))
        }
    }

    fun onQualityTagsChange(option: QualityTagsOption) {
        state.update { it.copy(params = it.params.copy(qualityTags = option)) }
    }

    fun onUndesiredContentPresetChange(index: Int) {
        state.update { it.copy(params = it.params.copy(undesiredContentPresetIndex = index)) }
    }

    /** 规划书 3.2：恢复模型默认值只影响当前新建任务，不动历史。 */
    fun restoreModelDefaults() {
        state.update { current ->
            current.copy(
                params = GenerationParams.defaultsFor(current.profile).copy(
                    prompt = current.promptTemplate,
                    negativePrompt = current.negativeTemplate,
                ),
                modelSwitchNotice = null,
            )
        }
    }
}
