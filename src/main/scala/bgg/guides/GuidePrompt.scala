package bgg.guides

private[guides] object GuidePrompt:
  private val MaxPublishers = 3

  private val VideoWanted =
    "A video spoken in English that teaches the whole physical game: an English title on a video in another " +
      "language won't do. Prefer the publisher's own or a well-known teaching " +
      "channel, and a YouTube address, with a real presenter rather than an AI voice. Not a review, a playthrough, a single turn, or a lesson for a digital version. " +
      "Search for the rulebook and the video separately, and leave enough searches for both."
  private val NoVideoWanted =
    "No video is needed: use null for video_url, and spend every search on the rulebook."

  def apply(search: GuideSearch): String =
    val game = search.game
    val publishers = game.publishers.getOrElse(Nil).take(MaxPublishers)
    val video = if search.video == VideoNeed.Wanted then VideoWanted else NoVideoWanted
    val avoid =
      if search.avoid.isEmpty then ""
      else
        s"\n\nThese addresses are no use (gone, rejected or not a PDF), so find others: ${search.avoid.mkString(", ")}"
    s"""Find links for this board game, for someone about to play it.
       |
       |Name: ${game.name}
       |First published: ${game.yearPublished.fold("unknown")(_.toString)}
       |Publisher: ${if publishers.isEmpty then "unknown" else publishers.mkString("; ")}
       |BoardGameGeek id: ${game.id.value}
       |
       |1. The main rulebook in English, the one that teaches the whole game, in its latest revision. Try the
       |publisher's own site first, then a distributor or the designer, then a well-known host of official rulebooks
       |(such as 1jour-1jeu). Link the PDF file itself: an address that opens the PDF, not a page about the game or
       |one with a download button. Only if no PDF can be found, give the page that offers it, such as a
       |BoardGameGeek file page; never a BoardGameGeek download link, which expires. Never a pirated copy, an
       |unofficial summary, or a reference or lore booklet. Many games have a later
       |edition with different rules: check which edition a file is for, and set edition_match. Only give a different
       |edition's rulebook if you found none for this one.
       |2. $video
       |
       |Links must be for this exact game, not a sequel or expansion. Copy addresses exactly as your search results show
       |them. Use null when you found nothing you are confident in: no link is better than a wrong one. In notes, say in
       |one sentence how sure you are and why. rulebook_edition is the edition or revision date if a result states
       |it.$avoid""".stripMargin
