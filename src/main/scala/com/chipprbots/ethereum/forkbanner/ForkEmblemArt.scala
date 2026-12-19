package com.chipprbots.ethereum.forkbanner

/** The fork emblems' art (spec 036): Glamsterdam's polar bear and Hegota's goat, each as 22 x 22 pixels in
  * [[ForkEmblem.Colours]]'s vocabulary (`.` transparent) and as 22 x 9 ASCII for the log and text mode. Drawn
  * actor/critic (spec 036 plan, art review); written by the art script, so change the drawing there, not here.
  */
private[ethereum] object ForkEmblemArt:

  val PolarBearPixels: Seq[String] = Seq(
    "......................",
    "...KKK..........KKK...",
    "..KFFFK........KFFFK..",
    ".KFFFFFKKKKKKKKFFFFFK.",
    ".KFFiFFKFFFFFFKFFiFFK.",
    ".KFiiiFFFFFFFFFFiiiFK.",
    ".KFFFFFFFFFFFFFFFFFFK.",
    "..KFFFFFFFFFFFFFFFFK..",
    "..KFFFFFFFFFFFFFFFFK..",
    ".KFFFFFFFFFFFFFFFFFFK.",
    ".KFFFFWkFFFFFFWkFFFFK.",
    ".KffFFkkFFFFFFkkFFffK.",
    "KffffFFFFWWWWFFFFffffK",
    ".KfffFFWNnNNNNWFFfffK.",
    ".KfffFFWWNNNNWWFFfffK.",
    ".KfffFWWWWkkWWWWFfffK.",
    "..KffFFWWkTTkWWFFffK..",
    "..KffFFWWWkkWWWFFffK..",
    "...KFFFFFWWWWFFFFFK...",
    "....KKFFFFFFFFFFKK....",
    "......KKFFFFFFKK......",
    "........KKKKKK........"
  )

  val PolarBearAscii: Seq[String] = Seq(
    "  .-.            .-.  ",
    " ( . '----------' . ) ",
    "  \\                /  ",
    "  /   (o)    (o)   \\  ",
    " |       .--.       | ",
    " |      (####)      | ",
    "  \\      \\  /      /  ",
    "   '.    '\\/'    .'   ",
    "     '-.______.-'     "
  )

  val GoatPixels: Seq[String] = Seq(
    "..KRK............KRK..",
    ".KRrRK..........KRrRK.",
    ".KRrRRK..KKKK..KRRrRK.",
    "..KRrRRKKBBBBKKRRrRK..",
    "...KKrRRBBBBBBRRrKK...",
    ".....KKBBBBBBBBKK.....",
    ".....KBBBBBBBBBBK.....",
    ".....KBBBBBBBBBBK.....",
    "....KBBBBBBBBBBBBK....",
    "..KKBBBYYBBBBYYBBBKK..",
    ".KBTTBBkkBBBBkkBBTTBK.",
    "KBTTBbBYYBBBBYYBbBTTBK",
    "KBBBKbbBBBBBBBBbbKBBBK",
    ".KKKKbbBBBBBBBBbbKKKK.",
    "....KbbBBBBBBBBbbK....",
    ".....KbBBBBBBBBbK.....",
    ".....KbBBBTTBBBbK.....",
    "......KBBkBBkBBK......",
    ".......KBBBBBBK.......",
    "........KggggK........",
    "........KggggK........",
    ".........KggK........."
  )

  val GoatAscii: Seq[String] = Seq(
    " \\\\                // ",
    "  \\\\_            _//  ",
    "    '\\\\.______.//'    ",
    " ___ /          \\ ___ ",
    "(___   =o=  =o=   ___)",
    "      \\   ..   /      ",
    "       \\  \\/  /       ",
    "        '.||.'        ",
    "          \\/          "
  )
