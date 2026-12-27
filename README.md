# RoyalTrade

Safe trading between two players. Both put items and coins in one window, and any change clears both confirmations.

- Trade requests by command
- Items and coins, with an optional coin tax
- A short lock before the trade completes
- Items that don't fit, or that a crash interrupted, wait for the player
- A log and an optional history for staff

## Requirements

Paper 26.2 or newer on Java 25. Optional: Vault and an economy plugin for coins, RoyalSkyblock 2026.52.2 or newer, RoyalBazaar, EconGuard and PlaceholderAPI.

## Documentation

[Setup, commands and configuration](https://royalmcplugins.github.io/plugins/royaltrade/)

For developers: [API and events](https://royalmcplugins.github.io/plugins/royaltrade/#for-developers)

A payment on hold: see the [payment recovery guide](docs/payment-recovery.md).

## Download

[GitHub releases](https://github.com/RoyalMCPlugins/RoyalTrade/releases)

## Building

Needs JDK 25 and Maven. The jar is `target/RoyalTrade.jar`.

```bash
mvn clean package
```

## License

[MIT](LICENSE)
