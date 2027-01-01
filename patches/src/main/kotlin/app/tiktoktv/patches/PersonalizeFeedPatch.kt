package app.tiktoktv.patches

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.patch.bytecodePatch
import app.tiktoktv.patches.shared.Constants.COMPATIBILITY_TIKTOK_TV
import com.android.tools.smali.dexlib2.iface.Method

private const val FEED_ITEM_LIST = "Lcom/ss/android/ugc/aweme/feed/model/FeedItemList;"
private const val AWE_ME_LIST = "Ljava/util/List;"
private const val PERSONALIZER = "Lapp/template/extension/extension/FeedPersonalizer;"
private const val CALL_SERVER_INTERCEPTOR = "Lcom/bytedance/retrofit2/CallServerInterceptor;"
private const val CHAIN = "Lcom/bytedance/retrofit2/d/a\$a;"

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

        // Step 2: capture search keywords and like/favorite actions from the same interceptor the
        //    opt-in "Debug search logging" patch already reads requests from.
        //
        // EXPERIMENTAL, not verified by a real build: everything above this point (re-ranking,
        // request capture) matches the single-instruction, no-branching style every other patch
        // in this repo uses, and is low-risk. The digg short-circuit below needs an actual
        // conditional return (if the request is a like and we answered locally, return that
        // answer instead of falling through to the real network call), which this repo's own
        // patches never do anywhere — there's no working example here to copy the branching
        // style from. addInstruction() takes one instruction per call, and it is not confirmed
        // that labels (":short_circuit_continue") resolve correctly across several separate
        // addInstruction() calls the way they would in a single smali file assembled at once.
        // If this block fails to build: delete it (down to the closing "}" noted below) and
        // keep everything above — re-ranking and signal capture both work independently of it.
        // If it builds but the app crashes immediately on any network activity: the branch
        // target was likely wrong; same rollback applies.
        mutableClassDefBy(CALL_SERVER_INTERCEPTOR).methods.forEach { method ->
            if (method.name == "intercept" && method.parameterTypes == listOf(CHAIN)) {
                // request = chain.request()
                method.addInstruction(
                    0,
                    "invoke-interface {p1}, $CHAIN->a()Lcom/bytedance/retrofit2/b/c;",
                )
                method.addInstruction(1, "move-result-object v0")

                // --- begin experimental short-circuit block (see note above) ---
                method.addInstruction(
                    2,
                    "invoke-static {v0}, $PERSONALIZER->shortCircuitDigg(Ljava/lang/Object;)Ljava/lang/Object;",
                )
                method.addInstruction(3, "move-result-object v1")
                method.addInstruction(4, "if-eqz v1, :short_circuit_continue")
                method.addInstruction(5, "return-object v1")
                method.addInstruction(6, ":short_circuit_continue")
                // --- end experimental short-circuit block ---

                method.addInstruction(
                    7,
                    "invoke-static {v0}, $PERSONALIZER->captureRequest(Ljava/lang/Object;)V",
                )
            }
        }
    }
    
}
