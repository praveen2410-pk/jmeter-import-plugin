import http from 'k6/http';

export default function () {
  http.post(
    'https://api.example.com/v1/users',
    JSON.stringify({
      name: 'John',
      age: 30
    }),
    {
      headers: {
        'Content-Type': 'application/json',
        'Authorization': 'Bearer abc123'
      }
    }
  );
}
