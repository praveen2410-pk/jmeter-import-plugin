Action()
{
	web_add_header("Authorization", "Bearer abc123");

	web_custom_request("create user",
		"URL=https://api.example.com/v1/users",
		"Method=POST",
		"Body={\"name\":\"John\",\"age\":30}",
		"EncType=application/json",
		"Mode=HTTP",
		LAST);

	return 0;
}
