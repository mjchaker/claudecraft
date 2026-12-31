package dev.claudecraft.duel;

/** The fighting styles Claude chooses between. The plugin carries them out tick by tick. */
enum Tactic {
    RUSH("run straight in and keep swinging", 1.6, 1.0, 0.15),
    CIRCLE("stay close and strafe around the opponent", 2.4, 0.85, 0.9),
    HIT_AND_RUN("step in to strike, then back out of reach", 2.4, 1.0, 0.35),
    KEEP_AWAY("hold distance and only strike what comes close", 4.5, 0.9, 0.6);

    final String description;
    /** Distance the bot tries to hold, in blocks. */
    final double distance;
    /** Share of full speed it moves at. */
    final double pace;
    /** Share of its movement that goes sideways when at that distance. */
    final double strafe;

    Tactic(String description, double distance, double pace, double strafe) {
        this.description = description;
        this.distance = distance;
        this.pace = pace;
        this.strafe = strafe;
    }
}
