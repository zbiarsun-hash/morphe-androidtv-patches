package app.tiktoktv.patches

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.patch.bytecodePatch
import app.tiktoktv.patches.shared.Constants.COMPATIBILITY_TIKTOK_TV
import com.android.tools.smali.dexlib2.iface.Method

private const val FEED_ITEM_LIST = "Lcom/ss/android/ugc/aweme/feed/model/FeedItemList;"
private const val AWE_ME_LIST = "Ljava/util/List;"
private const val PERSONALIZER = "Lapp/template/extension/extension/FeedPersonalizer;"

/** The static helper that fires the real (fire-and-forget) digg request — confirmed via jadx. */
private const val DIGG_HELPER = "Lcom/ss/android/ugc/aweme/tv/feed/fragment/interaction/b;"

/** Same response sinks RemoveFeedAdsPatch already instruments — real, exercised call sites. */
private val RESPONSE_SINKS = listOf(
    "Lcom/ss/android/ugc/aweme/tv/feed/fragment/g;" to FEED_ITEM_LIST,
    "Lcom/ss/android/ugc/aweme/tv/feed/fragment/m;" to FEED_ITEM_LIST,
    "Lcom/ss/android/ugc/aweme/tv/feed/fragment/d;" to FEED_ITEM_LIST,
    "Lcom/ss/android/ugc/aweme/tv/feed/c/d;" to FEED_ITEM_LIST,
    "Lcom/ss/android/ugc/aweme/tv/feed/c/a/d;" to AWE_ME_LIST,
)

private fun Method.parameterRegister(index: Int): Int {
    val registerCount = implementation?.registerCount
        ?: throw IllegalStateException("$name has no implementation")
    var offset = 0
    for (i in 0 until index) {
        offset += if (parameterTypes[i] == "J" || parameterTypes[i] == "D") 2 else 1
    }
    val parameterRegisters = parameterTypes.sumOf {
        if (it == "J" || it == "D") 2 else 1
    }
    return registerCount - parameterRegisters + offset
}

/**
 * Local-only, no-login feed personalization: re-orders the server's own feed/search responses
 * toward whatever the viewer has actually searched for and liked on this device, using the same
 * two hook points RemoveFeedAdsPatch and the search-debug patch already prove out in this repo.
 * Nothing here calls a new endpoint and nothing here touches account auth.
 */
@Suppress("unused")
val personalizeFeedPatch = bytecodePatch(
    name = "Personalize feed (local, no login)",
    description = "Reorders the feed/search responses the server already sent toward what this " +
        "device has searched for and liked, entirely on-device. Optional Supabase mirror is " +
        "off by default — see FeedPersonalizer's SUPABASE_* constants.",
    default = false,
) {
    compatibleWith(COMPATIBILITY_TIKTOK_TV)
    extendWith("extensions/extension.mpe")

    execute {
        // Step 1: re-rank whatever the server already returned, at the exact same sinks ad-removal uses.
        RESPONSE_SINKS.forEach { (owner, parameter) ->
            mutableClassDefBy(owner).methods.forEach { method ->
                method.parameterTypes.forEachIndexed { index, type ->
                    if (type != parameter) return@forEachIndexed
                    val register = method.parameterRegister(index)
                    val format = if (register > 15) "/range" else ""
                    method.addInstruction(
                        0,
                        "invoke-static$format {v$register}, " +
                            "$PERSONALIZER->observeAndRerank(Ljava/lang/Object;)V",
                    )
                }
            }
        }

        // Step 2: record a like signal into the local interest model. This targets
        // com.ss.android.ugc.aweme.tv.feed.fragment.interaction.b.a(String awemeId, int type) —
        // the static helper that fires the real (fire-and-forget, result-ignored) digg request.
        // It's a plain static method with two simple parameters (String, int), so this reuses
        // the exact same parameterRegister()-based, single-unconditional-instruction pattern as
        // Step 1 above — no branching, no label, nothing new added beyond what's already proven
        // safe in this repo. (An earlier attempt to short-circuit the low-level, shared
        // CallServerInterceptor class with a conditional return crashed the whole app at launch
        // with a VerifyError — see CHANGELOG/commit history. That approach is not used here.)
        mutableClassDefBy(DIGG_HELPER).methods.forEach { method ->
            if (method.name == "a" && method.parameterTypes == listOf("Ljava/lang/String;", "I")) {
                val strRegister = method.parameterRegister(0)
                val intRegister = method.parameterRegister(1)
                method.addInstruction(
                    0,
                    "invoke-static {v$strRegister, v$intRegister}, " +
                        "$PERSONALIZER->recordLikeSignal(Ljava/lang/String;I)V",
                )
            }
        }
    }
}
