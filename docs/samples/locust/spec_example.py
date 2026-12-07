from locust import HttpUser, task, between


class ApiUser(HttpUser):
    host = "https://api.example.com"
    wait_time = between(1, 3)

    @task
    def create_user(self):
        self.client.post(
            "/v1/users",
            json={"name": "John", "age": 30},
            headers={
                "Authorization": "Bearer abc123",
            },
        )
