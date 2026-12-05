​put in air is an Android cloud upload manager with a built-in privacy browser. It lets you upload large files to any website—like Proton Drive, SpaceByte, or JioAICloud—and keeps those uploads running at full speed even when you switch websites, go to your home screen, or lock your phone.

flowchart TD
    A[Open any cloud website in put in air] --> B[Select a file to upload]
    B --> C[App combines all chunks into 1 clean file card]
    C --> D{What do you do next?}
    D -->|Switch to another website| E[Old page stays active in background pool]
    D -->|Go to Android Home Screen| F[Foreground Service keeps network & CPU awake]
    D -->|Turn off / lock screen| F
    E --> G[Auto-Fix handles network drops & retries]
    F --> G
    G --> H[100% Upload Complete with SHA-256 Verification]

Why Use put in air?
​Normal mobile browsers pause or cancel large uploads the moment you open another website, switch apps, or turn off your screen. Many encrypted cloud drives also split files into hundreds of tiny chunks that clutter up download/upload managers.

​put in air fixes all of that automatically:

​Never Pauses in the Background: Keep uploading while browsing other sites, using other apps, or with your screen completely off.

​One Clean Card Per File: Even if a website splits a 1 GB video into 250 encrypted chunks, you only see one progress bar with the real filename, total size, and live speed.

​Built-In Auto-Fix: If your Wi-Fi flickers or a server drops a connection, the app automatically retries and recovers without making you restart the upload.

​Private & Ad-Free Browsing: Includes Brave-style ad blocking out of the box and a one-tap Tor / Orbot switch for private clearnet and .onion uploads.

Main Features at a Glance

Smart Browser: Works with strict modern web apps (like Proton Drive), features Chrome-style pull-down refresh, an expanding address bar with one-tap Copy Link and Paste & Go, and home screen favorites.

Effortless Upload Management: Swipe left or right anywhere on the Uploads screen to move between Uploading (with in-place Pause/Resume), Completed (your upload history), and Failed

​One-Tap Tor Mode: Flip the Direct / Tor switch at the top of the Uploads screen to route your browsing and uploads through Orbot.

Real-Time Speed & Proof: Smooth live progress bar, real-time speed meter, SHA-256 verification, and a Diagnostics tab that proves background transfers are running cleanly.

Quick Setup for Best Results

​1. Allow Unrestricted Battery: Open your phone's App Info → Battery → Unrestricted (or tap the prompt inside the app) so Android doesn't put uploads to sleep when your screen is locked.

2. Optional Tor Uploads: Install and turn on Orbot, then toggle Tor on in the top-right corner of the Uploads screen.


my notes 
i build this app by ai i have zero knowledge of code,
I built this app because on the internet I wasn't able to find any of this kind of app
