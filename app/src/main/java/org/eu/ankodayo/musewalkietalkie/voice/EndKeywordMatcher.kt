package org.eu.ankodayo.musewalkietalkie.voice

/**
 * 終話キーワード（「オーバー」）の判定。
 *
 * 認識エンジンに依存しない純粋な文字列処理として切り出してある
 * （どの認識エンジンでも同じ判定を使い、同じ条件で比べられるようにするため）。
 *
 * 判定の対象は制御語だけに限る。発話の本文は一切書き換えない
 * （本文の誤変換は、会話相手であるMuse本体の文脈解釈に任せる）。
 */
class EndKeywordMatcher(endKeywords: List<String> = DEFAULT_END_KEYWORDS) {
    companion object {
        /** 読み上げ側（TextToSpeechWrapper）が末尾に付ける終話キーワード。 */
        const val DEFAULT_END_KEYWORD = "オーバー"

        /**
         * 認識側で終話とみなす表記のゆらぎ。
         * 認識エンジンは「オーバー」を over / おーばー 等で返すことがある。
         * 判定はかな正規化（カタカナ→ひらがな、空白・句読点除去、長音の
         * 連続吸収、全角英字→半角）の上で行うため、ここには正規化後の形で
         * 効く候補を並べる。
         * 「おば」単独は「叔母」、「おおば」単独は「大葉」等との誤検知を
         * 避けるため入れない。
         */
        val DEFAULT_END_KEYWORDS = listOf(
            "おーばー", "おーば", "おうばー", "おうば",
            "おおばー", "おーばあ", // 長音を母音で書き起こした形
            "おーぶあー", "おーぶあ", // オーヴァー（ヴ→ゔ、ァ→ぁ の正規化後）
            "おーゔぁー", "おーゔぁ",
            "おばー",
            "over",
        )

        /**
         * 「オーバー」を単独で短く言ったときに、認識が化けやすい語。
         * 端末内認識（sherpa-onnx）は、前後の文脈が無い短い語を取り違えやすい。
         * 文中や文末でこれらを終話とみなすと誤送信になるため、通常の判定
         * （[splitAtEndKeyword]）には含めず、「間を置いて単独で言われた短い区間が
         * まるごとこの語だった」場合に限って呼び出し側が使う（[isIsolatedLookalike]）。
         */
        val ISOLATED_LOOKALIKES = listOf(
            "おーぷん", "おーばん", "おおば", "おば", "大葉", "大場",
        )

        /** 正規化で取り除く句読点・空白。 */
        private const val IGNORED_CHARS = "。、．，.,!?！？・… 　\t"
    }

    // 長いキーワードから先に照合する（「おーばー」を「おーば」で誤って切らないため）。
    // 候補も認識テキストと同じ正規化を通してから持つ。
    private val endKeywords: List<String> =
        endKeywords.map { normalize(it).text }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.length }

    /**
     * テキストの末尾が終話キーワードで終わっていれば、キーワードより前の部分を返す。
     * 終わっていなければ null。文の途中の「オーバー」（例:「オーバーヒートした」）は
     * 終話とみなさない。照合は正規化後の文字列で行い、返す「前部分」は
     * 元テキストから切り出す（正規化で文字が消えても位置がずれないよう対応表を持つ）。
     */
    fun splitAtEndKeyword(text: String): String? {
        val normalized = normalize(text)
        for (keyword in endKeywords) {
            if (!normalized.text.endsWith(keyword)) continue
            val keywordStartInNormalized = normalized.text.length - keyword.length
            val originalStart = if (keywordStartInNormalized == 0) {
                0
            } else {
                normalized.originalEndIndices[keywordStartInNormalized - 1]
            }
            return text.substring(0, originalStart)
                .trimEnd { it in IGNORED_CHARS }
                .trim()
        }
        return null
    }

    private val isolatedLookalikes: Set<String> =
        ISOLATED_LOOKALIKES.map { normalize(it).text }.filter { it.isNotEmpty() }.toSet()

    /**
     * テキスト全体が、単独の「オーバー」が化けた語（[ISOLATED_LOOKALIKES]）かどうか。
     * 文の一部に含まれるだけでは true にならない。
     */
    fun isIsolatedLookalike(text: String): Boolean = normalize(text).text in isolatedLookalikes

    /** 正規化結果。[originalEndIndices] は正規化後の各文字に対応する元テキストの終端位置。 */
    private class NormalizedText(val text: String, val originalEndIndices: List<Int>)

    /**
     * 終話判定用の正規化:
     *  - カタカナ→ひらがな（オーバー→おーばー、オーヴァー→おーゔぁー）
     *  - 空白・句読点の除去（「オーバー 。」「おー ばー」等を吸収）
     *  - 長音「ー」の連続を1つに（オーバーー→おーばー）
     *  - 全角英字は半角に、英字は小文字化（Ｏｖｅｒ→over、Over→over）
     */
    private fun normalize(text: String): NormalizedText {
        val builder = StringBuilder()
        val endIndices = mutableListOf<Int>()
        for ((index, rawChar) in text.withIndex()) {
            if (rawChar in IGNORED_CHARS) continue
            var ch = rawChar
            if (ch in 'ァ'..'ヶ') {
                ch = (ch.code - 0x60).toChar()
            }
            if (ch in 'Ａ'..'Ｚ' || ch in 'ａ'..'ｚ') {
                ch = (ch.code - 0xFEE0).toChar()
            }
            ch = ch.lowercaseChar()
            if (ch == 'ー' && builder.isNotEmpty() && builder.last() == 'ー') {
                // 連続する長音は吸収する。対応表の終端だけ進めておく。
                endIndices[endIndices.lastIndex] = index + 1
                continue
            }
            builder.append(ch)
            endIndices.add(index + 1)
        }
        return NormalizedText(builder.toString(), endIndices)
    }
}
