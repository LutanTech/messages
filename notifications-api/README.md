# Lutan Tech Messages Notifications API

A dependency free Node.js notification manager and API for the Android Messages app.

## Features

- Browser dashboard at `/admin`
- Create and upload one or many notifications as JSON
- Activate, deactivate and delete notifications
- Public Android endpoint at `/apps/native/messages/notifications`
- JSON file persistence with atomic writes
- HTTP Basic Authentication for all admin routes

## Requirements

Node.js 18 or newer.

## Run locally

1. Copy `.env.example` to `.env`.
2. Set a strong `ADMIN_USER` and `ADMIN_PASSWORD`.
3. Start the server with `npm start`.

The app uses only Node.js built in modules. No `npm install` is required.

Environment variables can also be set directly by the hosting panel:

- `PORT`: port supplied by the hosting provider
- `ADMIN_USER`: dashboard username
- `ADMIN_PASSWORD`: dashboard password
- `DATA_FILE`: optional absolute path to the JSON data file

For cPanel or Passenger, configure the application root as this directory, the startup file as `server.js`, and Node.js 18 or newer. Set the environment variables in the Node.js application setup. Keep the data directory in persistent writable storage and outside any public static directory.

## Public endpoint

`GET /apps/native/messages/notifications`

Example response:

```json
{
  "success": true,
  "version": 1,
  "notifications": [
    {
      "id": "NTF-000001",
      "type": "update",
      "title": "App update",
      "body": "A new version is available.",
      "added_at": "2026-12-15T08:30:00.000Z",
      "read": false,
      "urgency": "normal",
      "data": {
        "url": "https://www.lutan-tech.co.ke"
      }
    }
  ]
}
```

Only active notifications are returned. The server always returns `read: false` because read state belongs to each individual device.

## Admin API

All admin routes require HTTP Basic Authentication.

- `GET /admin/api/notifications`: list all notifications
- `POST /admin/api/notifications`: create one notification or upload multiple
- `PUT /admin/api/notifications/:id`: replace a notification
- `PATCH /admin/api/notifications/:id`: update supplied fields
- `DELETE /admin/api/notifications/:id`: delete a notification

A notification requires `title` and `body`. Optional fields are `id`, `type`, `added_at`, `urgency`, `data` and `active`.

Supported urgency values: `low`, `normal`, `high`, `critical`.

Upload either a JSON object, an array, or an object containing a `notifications` array. Maximum request body size is 1 MB.

## Security notes

Use HTTPS in production and set a long, unique admin password. The admin dashboard and every admin API route are protected. The public endpoint is intentionally read only.
