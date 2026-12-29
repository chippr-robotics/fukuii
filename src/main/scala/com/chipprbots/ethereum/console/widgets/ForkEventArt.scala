package com.chipprbots.ethereum.console.widgets

/** The fork event's pixel art (spec 036 US3): the fukuii alien celebrating, 28 x 26 pixels, one character a pixel in
  * [[ForkEventCard.Colours]]'s vocabulary (`.` transparent). Two frames: only the confetti moves. Drawn actor/critic
  * (spec 036 plan, art review); written by the art script, so change the drawing there, not here.
  */
private[console] object ForkEventArt:

  val Frames: Seq[Seq[String]] = Seq(
    Seq(
      ".Y...PP........YY.......VV..",
      ".Y.........C.......O........",
      "......KK...C.......OKK......",
      ".....KLLK....P.....KLLK.....",
      "....KLWLLK...P....KLLWLK..C.",
      "....KLLLLK........KLLLLK..C.",
      "OO...KLLK..........KLLK.....",
      "......KKdK........KdKK......",
      ".......KdK.KKKKKK.KdK.......",
      "........KdKHHhhHHKdK........",
      ".......KHHHGGGGGGHHHK.......",
      "......KHGGGGGGGGGGGGHK......",
      ".V..KKHGGEEEGGGGEEEGGHKK..PP",
      ".V.KHHGGEEEEEGGEEEEEGGHHK...",
      "..KhHHGGEWWEEGGEWWEEGGHHhK..",
      ".KHHLHHGEWWEEGGEWWEEGHHLHHK.",
      ".KHLLLHGEEEEEGGEEEEEGHLLLHK.",
      ".KHLLLHGEEEeEggEEEeEGHLLLHK.",
      ".KHHLHHggEEEggggEEEggHHLHHK.",
      "Y.KHHHgggMMMMMMMMMMgggHHHK..",
      "Y..KHggggMWWWWWWWWMggggHK.O.",
      "....KKggggMMMMMMMMggggKK..O.",
      "......KggggMTTTTMggggK......",
      ".......KggggMMMMggggK.......",
      "...CC...KKKggggggKKK...V....",
      "...........KKKKKK......V...."
    ),
    Seq(
      "...C...................VV...",
      "...C........................",
      ".YY...KK.......Y....KK..V...",
      ".....KAAK..CC..Y...KAAK.V...",
      "....KAWAAK........KAAWAK....",
      "....KAAAAK...PP...KAAAAK....",
      ".....KAAK..........KAAK...CC",
      "......KKdK........KdKK......",
      "O......KdK.KKKKKK.KdK.......",
      "O.......KdKHHhhHHKdK........",
      ".......KHHHGGGGGGHHHK.......",
      "......KHGGGGGGGGGGGGHK......",
      "....KKHGGEEEGGGGEEEGGHKK....",
      "...KHHGGEEEEEGGEEEEEGGHHK...",
      "..KhHHGGEWWEEGGEWWEEGGHHhK..",
      ".KHHLHHGEWWEEGGEWWEEGHHLHHK.",
      ".KHLLLHGEEEEEGGEEEEEGHLLLHK.",
      ".KHLLLHGEEEeEggEEEeEGHLLLHK.",
      ".KHHLHHggEEEggggEEEggHHLHHK.",
      "..KHHHgggMMMMMMMMMMgggHHHK..",
      "...KHggggMWWWWWWWWMggggHK...",
      "YY..KKggggMMMMMMMMggggKK....",
      "......KggggMTTTTMggggK....OO",
      ".......KggggMMMMggggK.......",
      "........KKKggggggKKK........",
      "...........KKKKKK..........."
    )
  )
