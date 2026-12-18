# Podcasts

A minimal, mindful podcast app for Android, designed with a focus on simplicity, privacy, and distraction-free listening—especially on e-ink devices like the Mudita Kompakt.

Built on the foundation of [CalmCast](https://github.com/davidraywilson/CalmCast), Podcasts continues the original project's goal of making technology useful again while adding features for listeners who want more control over their podcast libraries.

> "Let's make technology useful again."

## What is Podcasts?

Podcasts is a lightweight podcast player built with Kotlin and Jetpack Compose. It is designed to make discovering, organizing, and listening to podcasts straightforward without unnecessary distractions.

The interface prioritizes focused listening and works particularly well on minimalist Android devices and e-ink screens.

No account is required. Your subscriptions, listening preferences, and episode organization are managed locally on your device.

## Core principles

- **Simplicity:** Clear screens and straightforward controls.
- **Privacy:** No account requirement, advertising, or unnecessary tracking.
- **Intention:** A listening experience that puts you in control of what you hear and when.
- **Focus:** A clean interface designed to stay out of the way.
- **Offline listening:** Download episodes for listening without an internet connection.
- **Organization:** Tools to keep your podcast library manageable, even when subscriptions contain hundreds of episodes.

## Features

### Podcast library
- Browse and manage subscribed podcasts.
- Discover podcasts through search.
- View podcast details and available episodes.
- Refresh feeds to check for new episodes.

### Episode management
- Sort episodes by newest or oldest.
- Archive individual episodes.
- Select and archive multiple episodes at once.
- Archive episodes in bulk using an episode as a starting point, selecting older or newer episodes, or choosing all available episodes.
- Browse archived episodes separately.
- Restore archived episodes to the active episode list.
- Keep archived episodes from reappearing during feed refreshes.

### Listening
- Play and pause episodes.
- Resume listening.
- Download episodes for offline playback.
- Manage episode downloads.
- Use the sleep timer for timed listening sessions.

## Designed for mindful listening

Podcasts is especially suited to devices where a conventional smartphone experience can feel unnecessarily busy.

The goal is not to recreate every feature of a full-featured podcast platform. It's to provide the essentials in a thoughtful, usable package.

Whether you're listening to a few favorite shows or managing a library with hundreds of episodes, the app is designed to keep the experience simple and intentional.

## Privacy and data

Podcasts does not require an account.

- No advertising.
- No account-based profile.
- No unnecessary tracking or analytics.
- Subscriptions, preferences, and archive information are stored locally on the device.

The app does use network access to search for podcasts, retrieve RSS feeds, and download episodes. Podcast providers and feed hosts may therefore receive ordinary requests when you use those features.

## Technology

- **Language:** Kotlin
- **UI:** Jetpack Compose
- **Architecture:** MVVM
- **State management:** StateFlow
- **Persistence:** Room and local preferences
- **Playback:** Android media playback framework
- **Platform:** Android

## For developers

### Requirements
- Android Studio
- JDK compatible with the project's Gradle configuration
- Android SDK
- Android device or emulator

### Build from source

1. Clone the repository.
2. Open the project in Android Studio.
3. Allow Gradle to sync.
4. Build and run the app on an Android device or emulator.

The project is primarily developed and tested with the Mudita Kompakt in mind.

## Contributing

Contributions, bug reports, and suggestions are welcome.

Please keep proposed changes aligned with the project's priorities:

- Simplicity over unnecessary complexity.
- Privacy over data collection.
- Useful features over engagement-driven design.
- Reliable behavior on minimalist and e-ink devices.

## Acknowledgments

Podcasts is based on [CalmCast](https://github.com/davidraywilson/CalmCast), originally created by David Ray Wilson.

The original project provided the foundation for this app, including its focus on mindful design and e-ink devices.

## License

This project is licensed under the **GNU General Public License v3.0**. See [LICENSE](LICENSE) for details.
