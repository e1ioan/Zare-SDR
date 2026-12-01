package dev.carpathian.sdr.core.decoders.rds

/**
 * RDS G0 mapping, transcribed as protocol facts from Pira READBEST 1.5, section 4.2 (page 26),
 * https://www.pira.cz/rds/readbest.pdf. Controls are replacement except RadioText CR/LF. No
 * G1/G2/eRT support.
 */
internal object RdsCharset {
    private val columns =
        arrayOf(
            "áàéèíìóòúùÑÇŞβ¡Ĳ",
            "âäêëîïôöûüñçşğıĳ",
            "ªα©‰Ğěňőπ€£$←↑→↓",
            "º¹²³±İńűµ¿÷°¼½¾§",
            "ÁÀÉÈÍÌÓÒÚÙŘČŠŽÐĿ",
            "ÂÄÊËÎÏÔÖÛÜřčšžđŀ",
            "ÃÅÆŒŷÝÕØÞŊŔĆŚŹŤð",
            "ãåæœŵýõøþŋŕćśźťħ",
        )

    fun decode(code: Int): Char {
        require(code in 0..255)
        return when {
            code == 0x0d -> '\r'
            code == 0x0a -> '\n'
            code < 0x20 || code == 0x7f -> '\uFFFD'
            code == 0x24 -> '¤'
            code == 0x5e -> '―'
            code == 0x60 -> '‖'
            code == 0x7e -> '¯'
            code < 0x80 -> code.toChar()
            else -> columns[(code ushr 4) - 8][code and 15]
        }
    }
}
