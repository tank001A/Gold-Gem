# GOLD GEM

A server-side Fabric mod for Minecraft 26.3. Vanilla clients can join; no client-side mod is required.

## Compatibility

- Minecraft 26.3
- Fabric Loader 0.20.1
- Fabric API 0.170.0+26.3
- Java 25
- Gradle 9.9.4

## Build

Run:

```bash
gradle --no-daemon build
```

The mod JAR is written to `build/libs/`.

## Give the item

With operator permissions, run:

```text
/goldgem give
/goldgem give <player>
```

Hold the marked GOLD GEM gold ingot in your offhand to activate its powers.

## Current ability implementation

- **Midas Touch:** newly acquired apples convert individually; each has a 3% chance to become an enchanted golden apple.
- **Mark of the Beast:** send a player's exact name followed by `*` in chat while holding the gem in the offhand. The target glows for five minutes. Use the marked compass to list online marked players and select a teleport command.
- **Ichor:** 0.5% chance per player hit to transfer an eligible utility stack from the target's main inventory/hotbar.
- **Certain State:** 0.1% chance to apply a doubled base attack-damage hit.
- **Gluttony:** the third consecutive player kill clears gained bonus hearts and resets the streak; holder death clears the streak and bonus hearts.
- **Random Misfortune:** periodically applies random negative effects and damage to other players within 20 blocks.
- **Gilded Blitz:** attack a player while holding a golden apple in the main hand; the apple is not consumed. The sequence teleports and strikes three times, then damages nearby terrain.
- **Rayler:** sneak and use an empty hand while the gem is in the offhand. The beam lasts 15 seconds, reaches 110 blocks and incrementally destroys blocks while damaging entities.
- **Prophecy:** suspends nearby projectiles not owned by the holder; when more than 20 are caught, they are converted after two seconds.
- **Jacob's Ladder:** sneak and right-click while holding a golden carrot, looking at a player. Other players within 50 blocks receive levitation and lose half the maximum durability of each equipped armour piece.

## Development status

This is an in-progress implementation. The source has been committed, but a successful Gradle build and in-game multiplayer test have not yet been confirmed. Some features may need API adjustments or refinement after the first build.
